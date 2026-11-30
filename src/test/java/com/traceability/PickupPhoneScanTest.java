package com.traceability;

import com.traceability.account.AuditService;
import com.traceability.courier.GenericTrackingKey;
import com.traceability.identity.JwtService;
import com.traceability.inventory.*;
import com.traceability.tenancy.TenantAwareDataSource;
import com.traceability.tenancy.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * P1 (V250) — phone scans on Pickups, with the "via phone" custody marker.
 *
 * A pickup scan is 'phone' ONLY when PhoneScanSource verifies its relayEventId (the caller's own
 * live pairing, this tenant, the same code); every other case (no id, unknown id, another
 * worker's pairing, another tenant's event, a revoked / expired pairing, a different code) is a
 * normal hardware scan — accepted exactly as before, never rejected. A phone scan goes through
 * the SAME PickupSessionService.scan guards (DUPLICATE / LEG_ENDED / WRONG_CARRIER answer the
 * same and store nothing). The close copies the marker into the handed_to_courier events'
 * metadata; a hardware scan's metadata is the pre-P1 text. The race on the pickup_shipments
 * primary key answers DUPLICATE (was a 500). Isolation on an app_user connection with a
 * same-tenant positive control.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PickupPhoneScanTest {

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
    @Autowired TestRestTemplate     rest;
    @Autowired JdbcTemplate         jdbc;
    @Autowired JwtService           jwt;
    @Autowired PickupSessionService pickups;
    @MockBean  JobScheduler         jobScheduler;

    private static final AtomicLong TN = new AtomicLong(9_600_000_000L);
    private long seq = 0;

    /** One tenant: a worker (the scanner), a colleague, one product / variant, a Main location. */
    final class Shop {
        final UUID tenant, store, location, worker, colleague, variant;
        final String token;
        int k = 0;
        Shop(String name, boolean genericOn) {
            tenant = UUID.randomUUID(); store = UUID.randomUUID(); location = UUID.randomUUID();
            jdbc.update("INSERT INTO tenants (id, name, generic_courier_enabled) VALUES (?, ?, ?)", tenant, name, genericOn);
            jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'disconnected')",
                store, tenant, "pp-" + store + ".myshopify.com");
            jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", location, tenant);
            worker = user("Fatma"); colleague = user("Omar");
            UUID product = jdbc.queryForObject("INSERT INTO products (tenant_id, store_id, external_id, title, status) " +
                "VALUES (?, ?, ?, 'Tee', 'active') RETURNING id", UUID.class, tenant, store, "P-" + tenant);
            variant = jdbc.queryForObject("INSERT INTO variants (tenant_id, product_id, external_id, sku, title) " +
                "VALUES (?, ?, ?, 'TEE-M', 'M') RETURNING id", UUID.class, tenant, product, "V-" + tenant);
            token = jwt.issueAccessToken(worker, tenant, "worker");
        }
        UUID user(String name) {
            return jdbc.queryForObject("INSERT INTO users (tenant_id, name, email, password_hash, role, active) " +
                "VALUES (?, ?, ?, 'x', 'worker'::user_role, true) RETURNING id", UUID.class, tenant, name,
                name.toLowerCase() + "-" + UUID.randomUUID() + "@test.com");
        }
        /** A packed order with one packed piece and its forward leg (Bosta, or generic with {@code carrier}); the tracking number. */
        String parcel(String provider, String carrier, String state) {
            String tn = String.valueOf(TN.incrementAndGet());
            UUID order = jdbc.queryForObject("INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
                "VALUES (?, ?, ?, ?, 'packed'::order_status, now()) RETURNING id", UUID.class, tenant, store,
                "EXT-PP-" + UUID.randomUUID(), "#PP-" + (++k) + "-" + tenant.toString().substring(0, 4));
            UUID item = jdbc.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1) RETURNING id",
                UUID.class, tenant, order, variant);
            if ("generic".equals(provider)) {
                jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, internal_state, " +
                    "source, shopify_fulfillment_id, carrier_name) VALUES (?, ?, 'generic', ?, ?, ?::shipment_internal_state, " +
                    "'shopify_fulfillment', ?, ?)", tenant, order, tn, GenericTrackingKey.of(tn), state, "F-" + order, carrier);
            } else {
                jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', ?, ?::shipment_internal_state, 'forward')", tenant, order, tn, state);
            }
            String piece = UlidGenerator.generate();
            jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, current_location_id) " +
                "VALUES (?, ?, ?, ?, ?, 'packed'::piece_status, ?, ?)", piece, tenant, variant, "PC-" + piece,
                "Q" + String.format("%06d", Math.floorMod(piece.hashCode(), 999_999) + 1), order, location);
            jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed'::allocation_status)",
                tenant, item, piece);
            return tn;
        }
        String parcel() { return parcel("bosta", null, "created"); }
        UUID session() { return pickups.openSession(tenant, worker, LocalDate.now(), "10:00 to 13:00", null); }
    }

    /** A claimed pairing for the user; revoked / expired on request. */
    private UUID pairing(UUID tenant, UUID user, boolean revoked, boolean expired) {
        String device = "dev" + UUID.randomUUID().toString().replace("-", "");
        return jdbc.queryForObject(
            "INSERT INTO scan_pairings (tenant_id, station_device_id, station_user_id, pair_code_hash, device_secret_hash, " +
            "  pair_code_expires_at, claimed_at, expires_at, revoked_at, revoked_reason) " +
            "VALUES (?, ?, ?, ?, ?, now() + interval '2 minutes', now(), " +
            "        now() + (CASE WHEN ? THEN interval '-1 minute' ELSE interval '12 hours' END), " +
            "        CASE WHEN ? THEN now() END, CASE WHEN ? THEN 'unpaired' END) RETURNING id",
            UUID.class, tenant, device, user, "pc-" + UUID.randomUUID(), "ds-" + UUID.randomUUID(),
            expired, revoked, revoked);
    }

    private void revoke(UUID pairing) {
        jdbc.update("UPDATE scan_pairings SET revoked_at = now(), revoked_reason = 'unpaired' WHERE id = ?", pairing);
    }

    private UUID relay(UUID tenant, UUID pairing, String code) {
        return jdbc.queryForObject(
            "INSERT INTO scan_relay_events (tenant_id, pairing_id, seq, code, status) VALUES (?, ?, ?, ?, 'delivered') RETURNING id",
            UUID.class, tenant, pairing, ++seq, code);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> scan(Shop s, UUID session, String code, UUID relayEventId) {
        Map<String, Object> body = new HashMap<>();
        body.put("trackingNumber", code);
        if (relayEventId != null) body.put("relayEventId", relayEventId.toString());
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(s.token);
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> r = rest.exchange("http://localhost:" + port + "/api/v1/pickup-sessions/" + session + "/scans",
            HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
        assertThat(r.getStatusCode()).as(code + " → " + r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(Shop s, String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(s.token);
        ResponseEntity<Map> r = rest.exchange("http://localhost:" + port + path, HttpMethod.GET, new HttpEntity<>(h), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entry(Map<String, Object> res) { return (Map<String, Object>) res.get("entry"); }

    private String storedDevice(UUID session, String tn) {
        return jdbc.queryForObject("SELECT ps.scan_device FROM pickup_shipments ps JOIN shipments s ON s.id = ps.shipment_id " +
            "WHERE ps.pickup_id = ? AND s.tracking_number = ?", String.class, session, tn);
    }

    private int rows(UUID session) {
        return jdbc.queryForObject("SELECT COUNT(*)::int FROM pickup_shipments WHERE pickup_id = ?", Integer.class, session);
    }

    // ── v1: phone vs hardware ───────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void v1_onlyAVerifiedRelayEventIsPhone_everythingElseIsAcceptedAsHardware_andSessionAndManifestShowIt() {
        Shop a = new Shop("PP A", false), b = new Shop("PP B", false);
        UUID session = a.session();
        String t1 = a.parcel(), t2 = a.parcel(), t3 = a.parcel(), t4 = a.parcel(), t5 = a.parcel(),
               t6 = a.parcel(), t7 = a.parcel(), t8 = a.parcel();
        UUID mine = pairing(a.tenant, a.worker, false, false);

        // verified (code compared without whitespace) → phone
        Map<String, Object> phone = scan(a, session, t1, relay(a.tenant, mine, " " + t1 + " "));
        assertThat(phone.get("outcome")).isEqualTo("ACCEPTED");
        assertThat(entry(phone).get("scanDevice")).isEqualTo("phone");
        assertThat(storedDevice(session, t1)).isEqualTo("phone");

        // keyboard: no relayEventId → hardware, and the JSON is the pre-P1 shape (no scanDevice key)
        Map<String, Object> keyboard = scan(a, session, t2, null);
        assertThat(keyboard.get("outcome")).isEqualTo("ACCEPTED");
        assertThat(entry(keyboard)).doesNotContainKey("scanDevice");
        assertThat(storedDevice(session, t2)).isEqualTo("hardware");

        // another worker's pairing (same tenant) → hardware, still accepted
        UUID colleagues = pairing(a.tenant, a.colleague, false, false);
        assertThat(scan(a, session, t3, relay(a.tenant, colleagues, t3)).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(storedDevice(session, t3)).isEqualTo("hardware");
        // wrong code → hardware
        assertThat(scan(a, session, t4, relay(a.tenant, mine, t5)).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(storedDevice(session, t4)).isEqualTo("hardware");
        // unknown relayEventId → hardware
        assertThat(scan(a, session, t5, UUID.randomUUID()).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(storedDevice(session, t5)).isEqualTo("hardware");
        // another tenant's relay event (cross-tenant) → hardware
        UUID theirs = pairing(b.tenant, b.worker, false, false);
        assertThat(scan(a, session, t6, relay(b.tenant, theirs, t6)).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(storedDevice(session, t6)).isEqualTo("hardware");
        // revoked pairing → hardware; expired pairing → hardware
        UUID revoked = pairing(a.tenant, a.colleague, true, false);
        assertThat(scan(a, session, t7, relay(a.tenant, revoked, t7)).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(storedDevice(session, t7)).isEqualTo("hardware");
        revoke(mine);
        UUID expired = pairing(a.tenant, a.worker, false, true);
        assertThat(scan(a, session, t8, relay(a.tenant, expired, t8)).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(storedDevice(session, t8)).isEqualTo("hardware");

        // session detail: scanDevice on the phone scan only
        Map<String, Object> detail = get(a, "/api/v1/pickup-sessions/" + session);
        List<Map<String, Object>> scans = (List<Map<String, Object>>) detail.get("scans");
        assertThat(scans).hasSize(8);
        assertThat(scans.stream().filter(e -> "phone".equals(e.get("scanDevice"))).map(e -> e.get("trackingNumber")))
            .containsExactly(t1);
        assertThat(scans.stream().filter(e -> !e.containsKey("scanDevice")).count()).isEqualTo(7);

        // manifest (after close): same marker
        pickups.closeSession(a.tenant, session, a.worker);
        Map<String, Object> manifest = get(a, "/api/v1/pickup-sessions/" + session + "/manifest");
        List<Map<String, Object>> shipped = (List<Map<String, Object>>) manifest.get("shipments");
        assertThat(shipped.stream().filter(e -> "phone".equals(e.get("scanDevice"))).map(e -> e.get("trackingNumber")))
            .containsExactly(t1);
    }

    // ── v2: the same guards for a phone scan ────────────────────────────────

    @Test
    void v2_phoneScan_duplicateLegEndedWrongCarrier_answerTheSame_andStoreNothing() {
        Shop a = new Shop("PP Guards", false);
        UUID session = a.session();
        UUID mine = pairing(a.tenant, a.worker, false, false);
        String ok = a.parcel();
        assertThat(scan(a, session, ok, relay(a.tenant, mine, ok)).get("outcome")).isEqualTo("ACCEPTED");

        // DUPLICATE — by phone after a phone scan, and by phone after a hardware scan
        assertThat(scan(a, session, ok, relay(a.tenant, mine, ok)).get("outcome")).isEqualTo("DUPLICATE");
        String hw = a.parcel();
        assertThat(scan(a, session, hw, null).get("outcome")).isEqualTo("ACCEPTED");
        assertThat(scan(a, session, hw, relay(a.tenant, mine, hw)).get("outcome")).isEqualTo("DUPLICATE");
        assertThat(storedDevice(session, hw)).as("a duplicate never rewrites the first scan's device").isEqualTo("hardware");

        // LEG_ENDED — cancelled in Bosta
        String cancelled = a.parcel("bosta", null, "cancelled");
        assertThat(scan(a, session, cancelled, relay(a.tenant, mine, cancelled)).get("outcome")).isEqualTo("LEG_ENDED");
        assertThat(scan(a, session, cancelled, null).get("outcome")).isEqualTo("LEG_ENDED");
        assertThat(rows(session)).isEqualTo(2);

        // WRONG_CARRIER — own-courier store, one courier per session (G3)
        Shop g = new Shop("PP Generic", true);
        UUID gs = g.session();
        UUID gPair = pairing(g.tenant, g.worker, false, false);
        String aramex = g.parcel("generic", "Aramex", "created"), mylerz = g.parcel("generic", "Mylerz", "created");
        assertThat(scan(g, gs, aramex, relay(g.tenant, gPair, aramex)).get("outcome")).isEqualTo("ACCEPTED");
        Map<String, Object> phoneWrong = scan(g, gs, mylerz, relay(g.tenant, gPair, mylerz));
        Map<String, Object> hwWrong = scan(g, gs, mylerz, null);
        assertThat(phoneWrong.get("outcome")).isEqualTo("WRONG_CARRIER");
        assertThat(phoneWrong.get("carrier")).isEqualTo("Aramex");
        assertThat(phoneWrong).isEqualTo(hwWrong);
        assertThat(rows(gs)).isEqualTo(1);
        assertThat(storedDevice(gs, aramex)).isEqualTo("phone");
    }

    // ── v3: close copies the marker ─────────────────────────────────────────

    @Test
    void v3_close_copiesThePhoneMarkerIntoHandedToCourierMetadata_hardwareMetadataUnchanged() {
        Shop a = new Shop("PP Close", false);
        UUID session = a.session();
        UUID mine = pairing(a.tenant, a.worker, false, false);
        String byPhone = a.parcel(), byHand = a.parcel();
        scan(a, session, byPhone, relay(a.tenant, mine, byPhone));
        scan(a, session, byHand, null);

        PickupSessionService.CloseResult close = pickups.closeSession(a.tenant, session, a.worker);
        assertThat(close.shipmentsClosed()).isEqualTo(2);

        assertThat(handedMetadata(byPhone)).isEqualTo(
            "{\"event\": \"pickup_session_close\", \"pickup_id\": \"" + session + "\", \"scan_device\": \"phone\"}");
        assertThat(handedMetadata(byHand)).as("pre-P1 metadata, byte for byte (jsonb text)").isEqualTo(
            "{\"event\": \"pickup_session_close\", \"pickup_id\": \"" + session + "\"}");
        assertThat(handedActor(byPhone)).as("the actor is the signed-in (paired) worker who closed").isEqualTo(a.worker);
    }

    @Test
    void v3b_closeMetadata_text_isThePreP1StringForHardware() {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        assertThat(PickupSessionService.closeMetadata(id, "hardware"))
            .isEqualTo("{\"event\":\"pickup_session_close\",\"pickup_id\":\"" + id + "\"}");
        assertThat(PickupSessionService.closeMetadata(id, null))
            .isEqualTo("{\"event\":\"pickup_session_close\",\"pickup_id\":\"" + id + "\"}");
        assertThat(PickupSessionService.closeMetadata(id, "phone"))
            .isEqualTo("{\"event\":\"pickup_session_close\",\"pickup_id\":\"" + id + "\",\"scan_device\":\"phone\"}");
    }

    private String handedMetadata(String tn) {
        return jdbc.queryForObject("SELECT pe.metadata::text FROM piece_events pe JOIN shipments s ON s.id = pe.shipment_id " +
            "WHERE s.tracking_number = ? AND pe.event_type = 'handed_to_courier'", String.class, tn);
    }

    private UUID handedActor(String tn) {
        return jdbc.queryForObject("SELECT pe.actor_user_id FROM piece_events pe JOIN shipments s ON s.id = pe.shipment_id " +
            "WHERE s.tracking_number = ? AND pe.event_type = 'handed_to_courier'", UUID.class, tn);
    }

    // ── v4: the primary-key race answers DUPLICATE ──────────────────────────

    @Test
    void v4_concurrentScanOfTheSameParcel_losesOnThePrimaryKey_answersDuplicate_not500() throws Exception {
        Shop a = new Shop("PP Race", false);
        UUID session = a.session();
        String tn = a.parcel();
        UUID shipment = jdbc.queryForObject("SELECT id FROM shipments WHERE tracking_number = ?", UUID.class, tn);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection other = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres")) {
            other.setAutoCommit(false);
            // Another scanner's insert, not committed yet: the scan's DUPLICATE check can't see it.
            try (PreparedStatement ps = other.prepareStatement(
                    "INSERT INTO pickup_shipments (pickup_id, shipment_id, tenant_id, scanned_by_user_id) VALUES (?, ?, ?, ?)")) {
                ps.setObject(1, session); ps.setObject(2, shipment); ps.setObject(3, a.tenant); ps.setObject(4, a.colleague);
                ps.executeUpdate();
            }
            Future<PickupSessionService.ScanResult> racing = pool.submit(() -> pickups.scan(a.tenant, session, a.worker, tn, true));
            // Wait until the scan's INSERT is blocked on the other transaction's row lock.
            long deadline = System.currentTimeMillis() + 15_000;
            while (jdbc.queryForObject("SELECT COUNT(*)::int FROM pg_stat_activity WHERE wait_event_type = 'Lock' " +
                    "AND query ILIKE 'INSERT INTO pickup_shipments%'", Integer.class) == 0) {
                assertThat(System.currentTimeMillis()).as("the scan never reached its INSERT").isLessThan(deadline);
                assertThat(racing.isDone()).as("the scan finished before reaching the INSERT: " +
                    (racing.isDone() ? racing.get() : "")).isFalse();
                Thread.sleep(20);
            }
            other.commit();
            PickupSessionService.ScanResult result = racing.get(15, TimeUnit.SECONDS);
            assertThat(result.outcome()).isEqualTo(PickupSessionService.ScanOutcome.DUPLICATE);
        } finally {
            pool.shutdownNow();
        }
        assertThat(rows(session)).isEqualTo(1);
        assertThat(storedDevice(session, tn)).as("the winner's row is kept").isEqualTo("hardware");
        // The session still works afterwards.
        String next = a.parcel();
        assertThat(pickups.scan(a.tenant, session, a.worker, next).outcome()).isEqualTo(PickupSessionService.ScanOutcome.ACCEPTED);
    }

    // ── v5: app_user isolation ──────────────────────────────────────────────

    @Test
    void v5_asAppUser_phoneScanAndMarkerStayInTheirTenant_withSameTenantPositiveControl() {
        TenantAwareDataSource ds = new TenantAwareDataSource(
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        JdbcTemplate appJdbc = new JdbcTemplate(ds);
        PlatformTransactionManager appTxm = new DataSourceTransactionManager(ds);
        PhoneScanSource verifier = new PhoneScanSource(appJdbc, appTxm);
        InventoryLedger ledger = tx(new InventoryLedger(appJdbc), appTxm);
        PickupSessionService appPickups = new PickupSessionService(appJdbc, appTxm, ledger,
            mock(ShopifyInventoryService.class), new AuditService(appJdbc, new ObjectMapper()));

        Shop a = new Shop("PP Iso A", false), b = new Shop("PP Iso B", false);
        String tn = a.parcel();
        UUID pa = pairing(a.tenant, a.worker, false, false);
        UUID eventA = relay(a.tenant, pa, tn);

        // Tenant B can't verify A's relay event, even naming A's worker.
        assertThat(TenantContext.runAs(b.tenant, () -> verifier.isPhone(eventA, tn, a.worker))).isFalse();
        // Same-tenant positive control: verified, scanned and stored as phone — all as app_user.
        UUID session = TenantContext.runAs(a.tenant, () ->
            appPickups.openSession(a.tenant, a.worker, LocalDate.now(), "10:00 to 13:00", null));
        boolean viaPhone = TenantContext.runAs(a.tenant, () -> verifier.isPhone(eventA, tn, a.worker));
        assertThat(viaPhone).isTrue();
        PickupSessionService.ScanResult r = TenantContext.runAs(a.tenant, () -> appPickups.scan(a.tenant, session, a.worker, tn, viaPhone));
        assertThat(r.outcome()).isEqualTo(PickupSessionService.ScanOutcome.ACCEPTED);
        assertThat(r.entry().scanDevice()).isEqualTo("phone");

        String sql = "SELECT COUNT(*)::int FROM pickup_shipments WHERE pickup_id = ? AND scan_device = 'phone'";
        org.springframework.transaction.support.TransactionTemplate appTx =
            new org.springframework.transaction.support.TransactionTemplate(appTxm);
        Integer own = TenantContext.runAs(a.tenant, () -> appTx.execute(s -> appJdbc.queryForObject(sql, Integer.class, session)));
        Integer other = TenantContext.runAs(b.tenant, () -> appTx.execute(s -> appJdbc.queryForObject(sql, Integer.class, session)));
        assertThat(own).as("own tenant").isEqualTo(1);
        assertThat(other).as("other tenant sees nothing").isEqualTo(0);

        // Tenant B can't scan into (or even find) A's session.
        String bParcel = b.parcel();
        Throwable denied = Assertions.assertThrows(Exception.class, () -> TenantContext.runAs(b.tenant,
            () -> appPickups.scan(b.tenant, session, b.worker, bParcel, true)));
        assertThat(denied.getMessage()).contains("Session not found");

        // Close as app_user copies the marker.
        TenantContext.runAs(a.tenant, () -> appPickups.closeSession(a.tenant, session, a.worker));
        assertThat(handedMetadata(tn)).contains("\"scan_device\": \"phone\"");
    }

    @SuppressWarnings("unchecked")
    private static <T> T tx(T target, PlatformTransactionManager txm) {
        ProxyFactory pf = new ProxyFactory(target);
        pf.setProxyTargetClass(true);
        pf.addAdvice(new TransactionInterceptor(txm, new AnnotationTransactionAttributeSource()));
        return (T) pf.getProxy();
    }
}
