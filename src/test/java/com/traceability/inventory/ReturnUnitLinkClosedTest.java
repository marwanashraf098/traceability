package com.traceability.inventory;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Link from a closed session (approved 2026-11-28, the BRK-47010-EG follow-up): a label marked "Not the real piece"
 * (mismatch) in a CLOSED session can still be linked to the untracked unit it is — owner / manager, same guards, same
 * link table, same ledger event as linkUnit. The unit's Return To Receive alert carries "Already in stock as a scanned
 * label →" (labelUrl) to that row.
 *
 *   k1 the BROEK shape: unit Arrived · sellable, same-variant label scanned, manager "Not the real piece", session closed
 *      → the mismatch row has linkCandidates, the unit's Return To Receive has labelUrl to /returns?session=…&piece=…;
 *      manager links → row 'linked', one link row, event return_unit_linked (status unchanged), BOTH alerts close
 *   k2 a worker is refused (403 NEEDS_MANAGER) — nothing written, both alerts still open
 *   k3 every guard: open session (mismatch_session_not_closed), abandoned session, other variant, lost, on another
 *      order, not at the main warehouse, unit already linked to another label, unit taken by a Receiving line — each
 *      refused with its reason, no link row, and no labelUrl where the rule says there is no label
 *   k4 no undo on a closed session (409); an open session's mismatch row carries no linkCandidates
 *   x1 app_user: another tenant's closed session is a 404 and its unit's label is invisible; own-tenant link works
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReturnUnitLinkClosedTest {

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
    @Autowired ReturnSessionService sessions;
    @Autowired ReturnService returnService;
    @Autowired ShipmentLinkService shipmentLinkService;
    @Autowired InventoryLedger ledger;
    @Autowired ExceptionService exceptions;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean JobScheduler jobScheduler;

    record T(UUID id, UUID store, UUID location, UUID owner, UUID worker, UUID shirt, UUID scarf) {}
    record Parcel(UUID order, UUID shipment, String awb) {}
    /** A closed session holding the unit (marked sellable) and a mismatch label. */
    record Closed(UUID session, Parcel parcel, UUID line, String piece) {}

    final AtomicInteger seq = new AtomicInteger();

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── k1 ─────────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void k1_brokShape_mismatchInClosedSession_managerLinks_bothAlertsClose() {
        T t = tenant("k1");
        Closed c = closedWithMismatch(t, t.shirt());

        Map<String, Object> row = item(t, c.session(), c.piece());
        assertThat(row.get("disposition")).isEqualTo("mismatch");
        assertThat((List<Map<String, Object>>) row.get("linkCandidates")).singleElement()
            .satisfies(x -> assertThat(x.get("orderItemId")).isEqualTo(c.line().toString()));
        assertThat(toReceive(t)).singleElement().satisfies(a ->
            assertThat(a.get("labelUrl")).isEqualTo("/returns?session=" + c.session() + "&piece=" + c.piece()));
        assertThat(mismatchAlerts(t)).hasSize(1);

        Map<String, Object> res = link(t, c, "manager");
        assertThat(res.get("disposition")).isEqualTo("linked");
        assertThat(liveLinks(c.piece())).isEqualTo(1);
        assertThat(events(c.piece(), "return_unit_linked")).isEqualTo(1);
        assertThat(status(c.piece())).isEqualTo("available");
        assertThat(toReceive(t)).as("the unit is in stock as the label").isEmpty();
        assertThat(mismatchAlerts(t)).as("the row left 'mismatch'").isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM return_sessions WHERE id = ?", String.class, c.session()))
            .isEqualTo("closed");
    }

    // ── k2 ─────────────────────────────────────────────────────────────────────

    @Test
    void k2_workerRefused_nothingWritten() {
        T t = tenant("k2");
        Closed c = closedWithMismatch(t, t.shirt());
        assertThatThrownBy(() -> link(t, c, "worker"))
            .isInstanceOfSatisfying(ReturnSessionException.class,
                e -> assertThat(e.code()).isEqualTo(ReturnSessionException.Code.NEEDS_MANAGER));
        assertThat(liveLinks(c.piece())).isZero();
        assertThat(item(t, c.session(), c.piece()).get("disposition")).isEqualTo("mismatch");
        assertThat(toReceive(t)).hasSize(1);
        assertThat(mismatchAlerts(t)).hasSize(1);
    }

    // ── k3 guards ──────────────────────────────────────────────────────────────

    @Test
    void k3a_openSession_and_abandonedSession_refused() {
        T t = tenant("k3a");
        // Open: the mismatch is decided, the session still open.
        Parcel p = forwardRto(t);
        UUID line = line(t, p.order(), t.shirt(), 1);
        UUID s = session(t);
        scan(t, s, p.awb());
        arrived(t, s, p, line);
        String piece = availablePiece(t, t.shirt(), t.location());
        scan(t, s, code(piece));
        mismatch(t, s, piece);
        assertThat(item(t, s, piece)).as("no candidates on an open session's mismatch row").doesNotContainKey("linkCandidates");
        assertRefused(() -> TenantContext.runAs(t.id(), () ->
            sessions.linkUnit(s, piece, p.shipment(), line, 1, null, t.owner(), "owner")), "mismatch_session_not_closed");
        assertThat(toReceive(t)).singleElement().satisfies(a -> assertThat(a).doesNotContainKey("labelUrl"));
        assertThatThrownBy(() -> TenantContext.runAs(t.id(), () -> sessions.undoLinkUnit(s, piece, t.owner())))
            .isInstanceOf(ResponseStatusException.class);

        // Abandoned (not closed): refused too.
        TenantContext.runAs(t.id(), () -> { sessions.abandon(s, t.owner()); return null; });
        assertRefused(() -> TenantContext.runAs(t.id(), () ->
            sessions.linkUnit(s, piece, p.shipment(), line, 1, null, t.owner(), "owner")), "mismatch_session_not_closed");
        assertThat(liveLinks(piece)).isZero();
    }

    @Test
    void k3b_otherVariant_refused_noLabelOnTheAlert() {
        T t = tenant("k3b");
        Closed c = closedWithMismatch(t, t.scarf());   // the label is a scarf, the unit a shirt
        assertThat(item(t, c.session(), c.piece())).doesNotContainKey("linkCandidates");
        assertThat(toReceive(t)).singleElement().satisfies(a -> assertThat(a).doesNotContainKey("labelUrl"));
        assertRefused(() -> link(t, c, "owner"), "unit_not_linkable");
        assertThat(liveLinks(c.piece())).isZero();
    }

    @Test
    void k3c_lost_onAnotherOrder_notAtMain_refusedWithTheirReasons() {
        T t = tenant("k3c");
        Closed lost = closedWithMismatch(t, t.shirt());
        jdbc.update("UPDATE pieces SET status = 'lost'::piece_status WHERE id = ?", lost.piece());
        assertThat(toReceive(t)).filteredOn(a -> a.get("labelUrl") != null).isEmpty();
        assertRefused(() -> link(t, lost, "owner"), "piece_lost");

        T u = tenant("k3c2");
        Closed reserved = closedWithMismatch(u, u.shirt());
        UUID other = order(u);
        UUID otherLine = line(u, other, u.shirt(), 1);
        jdbc.update("UPDATE pieces SET status = 'reserved'::piece_status WHERE id = ?", reserved.piece());
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'active')",
            u.id(), otherLine, reserved.piece());
        assertThat(toReceive(u)).filteredOn(a -> a.get("labelUrl") != null).isEmpty();
        assertThatThrownBy(() -> link(u, reserved, "owner")).isInstanceOfSatisfying(ReturnSessionException.class, e -> {
            assertThat(e.details()).containsEntry("reason", "piece_on_another_order");
            assertThat(e.messageEn()).contains(number(other));
        });

        T w = tenant("k3c3");
        Closed away = closedWithMismatch(w, w.shirt());
        UUID shop = UUID.randomUUID();
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Shop', false)", shop, w.id());
        jdbc.update("UPDATE pieces SET current_location_id = ? WHERE id = ?", shop, away.piece());
        assertThat(toReceive(w)).filteredOn(a -> a.get("labelUrl") != null).isEmpty();
        assertRefused(() -> link(w, away, "owner"), "piece_not_at_main");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM untracked_unit_piece_links WHERE tenant_id IN (?, ?, ?)",
            Integer.class, t.id(), u.id(), w.id())).isZero();
    }

    @Test
    void k3d_unitAlreadyLinked_or_takenByReceiving_refused() {
        T t = tenant("k3d");
        // Two labels in one closed session for ONE unit: the first link wins, the second is refused.
        Parcel p = forwardRto(t);
        UUID line = line(t, p.order(), t.shirt(), 1);
        UUID s = session(t);
        scan(t, s, p.awb());
        arrived(t, s, p, line);
        String first = availablePiece(t, t.shirt(), t.location());
        String second = availablePiece(t, t.shirt(), t.location());
        scan(t, s, code(first));
        scan(t, s, code(second));
        mismatch(t, s, first);
        mismatch(t, s, second);
        TenantContext.runAs(t.id(), () -> sessions.close(s, t.owner()));
        TenantContext.runAs(t.id(), () -> sessions.linkUnit(s, first, p.shipment(), line, 1, null, t.owner(), "owner"));
        assertThat(item(t, s, second)).doesNotContainKey("linkCandidates");
        assertRefused(() -> TenantContext.runAs(t.id(), () ->
            sessions.linkUnit(s, second, p.shipment(), line, 1, null, t.owner(), "owner")), "unit_not_linkable");

        // A unit a Receiving line already took: no label on the alert (it is resolved by the receipt), link refused.
        T u = tenant("k3d2");
        Closed c = closedWithMismatch(u, u.shirt());
        UUID intake = jdbc.queryForObject("SELECT id FROM untracked_unit_intakes WHERE shipment_id = ? AND undone_at IS NULL",
            UUID.class, c.parcel().shipment());
        UUID receipt = jdbc.queryForObject("INSERT INTO receipts (tenant_id, location_id) VALUES (?, ?) RETURNING id",
            UUID.class, u.id(), u.location());
        jdbc.update("INSERT INTO receipt_lines (tenant_id, receipt_id, variant_id, quantity, return_order_id, return_source) " +
            "VALUES (?, ?, ?, 1, ?, ?)", u.id(), receipt, u.shirt(), c.parcel().order(), "untracked_unit:" + intake);
        assertThat(TenantContext.runAs(u.id(), () -> jdbc.queryForList(UntrackedUnitLinks.SCANNED_LABEL_FOR_UNIT_SQL, intake)))
            .isEmpty();
        assertRefused(() -> link(u, c, "owner"), "unit_not_linkable");
        assertThat(liveLinks(c.piece())).isZero();
    }

    // ── k4 ─────────────────────────────────────────────────────────────────────

    @Test
    void k4_noUndoOnAClosedSession() {
        T t = tenant("k4");
        Closed c = closedWithMismatch(t, t.shirt());
        link(t, c, "owner");
        assertThatThrownBy(() -> TenantContext.runAs(t.id(), () -> sessions.undoLinkUnit(c.session(), c.piece(), t.owner())))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(liveLinks(c.piece())).isEqualTo(1);
    }

    // ── x1 app_user ────────────────────────────────────────────────────────────

    @Test
    void x1_appUser_otherTenantsClosedSession404_labelInvisible_ownWorks() {
        DataSource ds = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        JdbcTemplate appJdbc = new JdbcTemplate(ds);
        TransactionTemplate appTx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        ReturnSessionService appSessions = new ReturnSessionService(appJdbc, ledger, returnService, shipmentLinkService, Clock.systemUTC());

        T a = tenant("xa");
        T b = tenant("xb");
        Closed ca = closedWithMismatch(a, a.shirt());
        Closed cb = closedWithMismatch(b, b.shirt());
        UUID bIntake = jdbc.queryForObject("SELECT id FROM untracked_unit_intakes WHERE shipment_id = ? AND undone_at IS NULL",
            UUID.class, cb.parcel().shipment());

        // Tenant A on app_user: B's unit has no label; B's closed session is a 404; nothing written.
        List<Map<String, Object>> seen = TenantContext.runAs(a.id(), () -> appTx.execute(x ->
            appJdbc.queryForList(UntrackedUnitLinks.SCANNED_LABEL_FOR_UNIT_SQL, bIntake)));
        assertThat(seen).isEmpty();
        assertThatThrownBy(() -> TenantContext.runAs(a.id(), () -> appTx.execute(x -> appSessions.linkUnit(cb.session(),
            cb.piece(), cb.parcel().shipment(), cb.line(), 1, null, a.owner(), "owner"))))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
        assertThat(liveLinks(cb.piece())).isZero();

        // Positive control: B's own label IS found for B on app_user, and A links its own on app_user.
        List<Map<String, Object>> own = TenantContext.runAs(b.id(), () -> appTx.execute(x ->
            appJdbc.queryForList(UntrackedUnitLinks.SCANNED_LABEL_FOR_UNIT_SQL, bIntake)));
        assertThat(own).singleElement().satisfies(r -> assertThat(r.get("piece_id")).isEqualTo(cb.piece()));
        TenantContext.runAs(a.id(), () -> appTx.execute(x -> appSessions.linkUnit(ca.session(), ca.piece(),
            ca.parcel().shipment(), ca.line(), 1, null, a.owner(), "owner")));
        assertThat(liveLinks(ca.piece())).isEqualTo(1);
        assertThat(item(a, ca.session(), ca.piece()).get("disposition")).isEqualTo("linked");
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    /** BRK-47010-EG: RTO parcel with an untracked shirt line, its unit Arrived · sellable, a label of {@code labelVariant}
     *  scanned, "Not the real piece" by the owner, session closed. */
    private Closed closedWithMismatch(T t, UUID labelVariant) {
        Parcel p = forwardRto(t);
        UUID line = line(t, p.order(), t.shirt(), 1);
        UUID s = session(t);
        scan(t, s, p.awb());
        arrived(t, s, p, line);
        String piece = availablePiece(t, labelVariant, t.location());
        scan(t, s, code(piece));
        mismatch(t, s, piece);
        TenantContext.runAs(t.id(), () -> sessions.close(s, t.owner()));
        return new Closed(s, p, line, piece);
    }

    private void mismatch(T t, UUID s, String piece) {
        TenantContext.runAs(t.id(), () -> sessions.disposition(s, piece, "mismatch", null, null, t.owner(), "owner"));
    }

    private Map<String, Object> link(T t, Closed c, String role) {
        UUID actor = "worker".equals(role) ? t.worker() : t.owner();
        return TenantContext.runAs(t.id(), () -> sessions.linkUnit(c.session(), c.piece(), c.parcel().shipment(), c.line(),
            1, null, actor, role));
    }

    private void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ReturnSessionException.class, e -> {
            assertThat(e.code()).isEqualTo(ReturnSessionException.Code.LINK_REFUSED);
            assertThat(e.details()).containsEntry("reason", reason);
            assertThat(e.messageAr()).isNotBlank();
        });
    }

    private void arrived(T t, UUID s, Parcel p, UUID line) {
        TenantContext.runAs(t.id(), () -> sessions.unitArrived(s, p.shipment(), line, 1, "sellable", t.owner()));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> item(T t, UUID s, String piece) {
        Map<String, Object> detail = TenantContext.runAs(t.id(), () -> sessions.getSession(s));
        return ((List<Map<String, Object>>) detail.get("items")).stream()
            .filter(i -> piece.equals(i.get("piece_id"))).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> toReceive(T t) {
        return TenantContext.runAs(t.id(), () -> exceptions.detectAllOpen()).stream()
            .filter(e -> "return_to_receive".equals(e.get("type"))).toList();
    }

    private List<Map<String, Object>> mismatchAlerts(T t) {
        return TenantContext.runAs(t.id(), () -> exceptions.detectAllOpen()).stream()
            .filter(e -> "return_mismatch".equals(e.get("type"))).toList();
    }

    private int liveLinks(String piece) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM untracked_unit_piece_links WHERE piece_id = ? AND undone_at IS NULL",
            Integer.class, piece);
    }

    private int events(String piece, String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM piece_events WHERE piece_id = ? AND event_type = ?",
            Integer.class, piece, type);
    }

    private String status(String piece) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece);
    }

    private String code(String piece) {
        return jdbc.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, piece);
    }

    private String number(UUID order) {
        return jdbc.queryForObject("SELECT number FROM orders WHERE id = ?", String.class, order);
    }

    private UUID session(T t) {
        return TenantContext.runAs(t.id(), () -> sessions.createSession(null, t.owner()));
    }

    private void scan(T t, UUID s, String code) {
        TenantContext.runAs(t.id(), () -> sessions.scan(s, code, t.location(), t.owner()));
    }

    private UUID order(T t) {
        int k = seq.incrementAndGet();
        return jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at) " +
            "VALUES (?, ?, ?, ?, 'new'::order_status, 'cod'::order_payment_method, now()) RETURNING id",
            UUID.class, t.id(), t.store(), "gid://shopify/Order/LC" + k + "-" + t.id(), "#LC" + k);
    }

    private Parcel forwardRto(T t) {
        UUID o = order(t);
        String awb = String.valueOf(7_600_000_000L + seq.incrementAndGet());
        UUID id = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, raw) " +
            "VALUES (?, ?, 'bosta', ?, 'returned'::shipment_internal_state, 'forward', ?::jsonb) RETURNING id",
            UUID.class, t.id(), o, awb,
            "{\"type\": {\"code\": 20, \"value\": \"Return to Origin\"}, \"state\": {\"code\": 46, \"value\": \"Returned to business\"}}");
        return new Parcel(o, id, awb);
    }

    private UUID line(T t, UUID order, UUID variant, int qty) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, ?)",
            id, t.id(), order, variant, qty);
        return id;
    }

    private String availablePiece(T t, UUID variant, UUID location) {
        String piece = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at) " +
            "VALUES (?, ?, ?, ?, 'C' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'available'::piece_status, ?, now())",
            piece, t.id(), variant, "LC-" + piece, piece, location);
        return piece;
    }

    private T tenant(String name) {
        UUID id = UUID.randomUUID(), store = UUID.randomUUID(), owner = UUID.randomUUID(), worker = UUID.randomUUID(),
             location = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Closed " + name);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'disconnected')",
            store, id, "closed-" + name + "-" + id.toString().substring(0, 6) + ".myshopify.com");
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) VALUES (?, ?, 'Owner', ?, 'h', 'owner', true)",
            owner, id, "owner-" + owner + "@test.local");
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) VALUES (?, ?, 'Worker', ?, 'h', 'worker', true)",
            worker, id, "worker-" + worker + "@test.local");
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", location, id);
        UUID shirtP = UUID.randomUUID(), scarfP = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Eagle Tee', 'active')",
            shirtP, id, store, "P-shirt-" + id);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Wool Scarf', 'active')",
            scarfP, id, store, "P-scarf-" + id);
        UUID shirt = UUID.randomUUID(), scarf = UUID.randomUUID();
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'L / Black', 'ET-L')",
            shirt, id, shirtP, "V-" + shirt);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'Grey', 'SC-G')",
            scarf, id, scarfP, "V-" + scarf);
        return new T(id, store, location, owner, worker, shirt, scarf);
    }
}
