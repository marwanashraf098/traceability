package com.traceability.inventory;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.portal.ReturnRequestService;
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
 * Defect replacement S5 (approved 2026-11-28) — Scan returns grading of a returned piece ({@link ReturnGradingHints}).
 *
 *   d1 a REPLACEMENT request, reason damaged: the row says so (replacementDefect); Restock without confirm → 409
 *      RESTOCK_CONFIRM_REQUIRED replacement_damaged and nothing moves; with confirm → restocked; Damaged needs nothing
 *   d2 reason wrong_item, and a swap with reason damaged: no hint, Restock as before
 *   o1 a portal Bosta exchange whose replacement was DELIVERED: its new piece scanned back → unexpected stays false,
 *      return_kind unchanged, the row warns (confirmRequired), Restock without confirm → 409 outgoing_exchange_piece,
 *      with confirm → restocked; ONE alert exchange_replacement_returned (a re-scan adds none), naming the original order,
 *      the request and the piece, linking to the request; the request's event + drawer key; a manager's resolve clears it
 *   o2 a dashboard exchange (no request): warning + confirm; the alert links to the original order; it clears when the
 *      exchanges row is settled (return_received)
 *   o3 another courier (G4b, generic leg delivered): decided before the G3 marking — confirm + alert
 *   o4 a Lookup exchange still with the courier: the warning only — Restock without confirm works, no alert, no event
 *   o5 the request already exchanged, or a genuine request on the replacement order: no hint, no alert
 *   o6 the alert clears when the request ends (closed)
 *   o7 the alert is raised by the SCAN — still there after Damaged, and after Not the real piece
 *   e1 restockConfirmed refuses exactly like disposition(): no / another tenant, piece not in the session, item not
 *      pending (no second write), session not open; a worker may restock on both
 *   k1 an ordinary return: the row and the request detail carry none of the new keys
 *   a1 app_user: hints, the confirm and the alert work under RLS; another tenant sees nothing
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReturnGradingHintsTest {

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
    @Autowired ReturnRequestService requestService;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean JobScheduler jobScheduler;

    record T(UUID id, UUID store, UUID location, UUID owner, UUID shirt) {}
    /** An exchange's replacement: its internal order, the piece that went OUT, its forward leg. */
    record R(UUID order, String piece, UUID shipment, UUID exchange) {}

    static final String ALERT = "exchange_replacement_returned";
    final AtomicInteger seq = new AtomicInteger();

    @AfterEach
    void clear() { TenantContext.clear(); }

    // ── d1 / d2: D1 ────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void d1_damagedReplacement_hint_restockNeedsConfirm_damagedDoesNot() {
        T t = tenant("d1");
        UUID original = order(t, "#D1");
        String old = deliveredPiece(t, original);
        UUID rr = request(t, original, "approved", "replacement");
        item(t, rr, old, "damaged");
        String old2 = deliveredPiece(t, original);
        item(t, rr, old2, "damaged");

        UUID s = session(t);
        scan(t, s, old);
        Map<String, Object> row = row(t, s, old);
        assertThat((Map<String, Object>) row.get("replacementDefect")).containsEntry("reason", "damaged");
        assertThat(row).doesNotContainKey("outgoingExchange");

        assertThatThrownBy(() -> grade(t, s, old, "restock", null, false))
            .isInstanceOfSatisfying(ReturnSessionException.class, e -> {
                assertThat(e.code()).isEqualTo(ReturnSessionException.Code.RESTOCK_CONFIRM_REQUIRED);
                assertThat(e.details()).containsEntry("reason", "replacement_damaged");
                assertThat(e.messageEn()).isEqualTo("The customer said this item is damaged. Restock it anyway?");
                assertThat(e.messageAr()).isNotBlank();
            });
        assertThat(status(old)).as("nothing moved").isEqualTo("return_pending_inspection");
        assertThat(row(t, s, old).get("disposition")).isEqualTo("pending");

        grade(t, s, old, "restock", null, true);
        assertThat(status(old)).isEqualTo("available");

        scan(t, s, old2);
        grade(t, s, old2, "damaged", "Customer reported: damaged", false);
        assertThat(status(old2)).as("Damaged needs no confirm").isEqualTo("damaged");
    }

    @Test
    void d2_wrongItemReplacement_andDamagedSwap_noHint_restockAsBefore() {
        T t = tenant("d2");
        UUID o1 = order(t, "#D2A");
        String wrong = deliveredPiece(t, o1);
        item(t, request(t, o1, "approved", "replacement"), wrong, "wrong_item");
        UUID o2 = order(t, "#D2B");
        String swap = deliveredPiece(t, o2);
        item(t, request(t, o2, "approved", "swap"), swap, "damaged");

        UUID s = session(t);
        scan(t, s, wrong);
        scan(t, s, swap);
        assertThat(row(t, s, wrong)).doesNotContainKeys("replacementDefect", "outgoingExchange");
        assertThat(row(t, s, swap)).doesNotContainKeys("replacementDefect", "outgoingExchange");
        grade(t, s, wrong, "restock", null, false);
        grade(t, s, swap, "restock", null, false);
        assertThat(status(wrong)).isEqualTo("available");
        assertThat(status(swap)).isEqualTo("available");
    }

    // ── o1–o6: D2 ──────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void o1_portalBostaReplacementDelivered_warnConfirm_oneAlert_eventDrawer_resolve() {
        T t = tenant("o1");
        UUID original = order(t, "#O1");
        String old = deliveredPiece(t, original);
        UUID rr = request(t, original, "pickup_booked", "replacement");
        item(t, rr, old, "damaged");
        R r = bostaReplacement(t, original, "delivered", "delivered");
        jdbc.update("UPDATE exchanges SET return_request_id = ? WHERE id = ?", rr, r.exchange());

        UUID s = session(t);
        scan(t, s, r.piece());
        Map<String, Object> row = row(t, s, r.piece());
        assertThat(row.get("unexpected")).as("D2 pieces stay unexpected=false").isEqualTo(false);
        Map<String, Object> hint = (Map<String, Object>) row.get("outgoingExchange");
        assertThat(hint).containsEntry("confirmRequired", true).containsEntry("courier", "bosta")
            .containsEntry("originalOrderNumber", "#O1")
            .containsEntry("requestReference", reference(rr));
        assertThat(hint.get("orderNumber")).isEqualTo(number(r.order()));
        assertThat(returnKind(r.piece())).as("the label is unchanged").isEqualTo("customer_after_delivery");

        assertThatThrownBy(() -> grade(t, s, r.piece(), "restock", null, false))
            .isInstanceOfSatisfying(ReturnSessionException.class, e -> {
                assertThat(e.code()).isEqualTo(ReturnSessionException.Code.RESTOCK_CONFIRM_REQUIRED);
                assertThat(e.details()).containsEntry("reason", "outgoing_exchange_piece");
                assertThat(e.messageEn()).startsWith("This is the new piece sent to the customer, not the one coming back.");
            });
        assertThat(status(r.piece())).isEqualTo("return_pending_inspection");

        List<Map<String, Object>> alerts = alerts(t);
        assertThat(alerts).hasSize(1);
        Map<String, Object> a = alerts.get(0);
        assertThat(a.get("order_id")).as("the ORIGINAL order").isEqualTo(original);
        assertThat(a.get("severity")).isEqualTo("MEDIUM");
        assertThat((String) a.get("descriptionEn")).startsWith("Customer didn't get the replacement — rebook or refund.")
            .contains("#O1").contains(reference(rr)).contains(code(r.piece()));
        assertThat((String) a.get("descriptionAr")).startsWith("لم يستلم العميل البديل");
        assertThat(a.get("actionUrl")).isEqualTo("/exchanges?tab=requests&request=" + rr);

        scan(t, s, r.piece());   // a re-scan in the same session writes nothing new
        assertThat(alerts(t)).as("raised once").hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM return_request_events WHERE request_id = ? " +
            "AND event_type = 'outgoing_piece_returned'", Integer.class, rr)).isEqualTo(1);
        Map<String, Object> detail = TenantContext.runAs(t.id(), () -> requestService.detail(rr));
        assertThat((List<Map<String, Object>>) detail.get("replacementCameBack"))
            .extracting(m -> m.get("pieceId")).containsExactly(r.piece());

        grade(t, s, r.piece(), "restock", null, true);
        assertThat(status(r.piece())).isEqualTo("available");
        assertThat(alerts(t)).as("grading doesn't settle the customer's exchange").hasSize(1);

        TenantContext.runAs(t.id(), () -> exceptions.resolve(ALERT, (String) a.get("subject_key"), t.owner(), "rebooked"));
        assertThat(alerts(t)).as("a manager's resolve clears it").isEmpty();
    }

    @Test
    void o2_dashboardExchange_confirm_alertLinksTheOriginalOrder_clearsWhenSettled() {
        T t = tenant("o2");
        UUID original = order(t, "#O2");
        R r = bostaReplacement(t, original, "delivered", "delivered");

        UUID s = session(t);
        scan(t, s, r.piece());
        assertThatThrownBy(() -> grade(t, s, r.piece(), "restock", null, false))
            .isInstanceOf(ReturnSessionException.class);
        List<Map<String, Object>> alerts = alerts(t);
        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).get("request_id")).isNull();
        assertThat(alerts.get(0).get("actionUrl")).isEqualTo("/orders/" + original);
        assertThat((String) alerts.get(0).get("descriptionEn")).doesNotContain("request");

        jdbc.update("UPDATE exchanges SET status = 'return_received' WHERE id = ?", r.exchange());
        assertThat(alerts(t)).as("the exchange settled").isEmpty();
    }

    @Test
    void o3_otherCourierDelivered_decidedBeforeTheG3Marking_confirmAndAlert() {
        T t = tenant("o3");
        UUID original = order(t, "#O3");
        String old = deliveredPiece(t, original);
        UUID rr = request(t, original, "approved", "swap");
        item(t, rr, old, "wrong_size");
        R r = genericReplacement(t, rr, "delivered", "delivered");

        UUID s = session(t);
        scan(t, s, r.piece());
        assertThat(jdbc.queryForObject("SELECT internal_state::text FROM shipments WHERE id = ?", String.class, r.shipment()))
            .as("G3 still marks the generic leg returned").isEqualTo("returned");
        @SuppressWarnings("unchecked")
        Map<String, Object> hint = (Map<String, Object>) row(t, s, r.piece()).get("outgoingExchange");
        assertThat(hint).as("not Bosta → \"the courier\"").containsEntry("courier", "other");
        assertThatThrownBy(() -> grade(t, s, r.piece(), "restock", null, false))
            .isInstanceOfSatisfying(ReturnSessionException.class,
                e -> assertThat(e.details()).containsEntry("reason", "outgoing_exchange_piece"));
        assertThat(alerts(t)).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void o4_lookupExchangeWithTheCourier_warningOnly_noConfirm_noAlert() {
        T t = tenant("o4");
        UUID original = order(t, "#O4");
        String old = deliveredPiece(t, original);
        UUID rr = request(t, original, "approved", "swap");
        jdbc.update("UPDATE return_requests SET origin = 'lookup' WHERE id = ?", rr);
        item(t, rr, old, "wrong_size");
        R r = genericReplacement(t, rr, "with_courier", "with_courier");

        UUID s = session(t);
        scan(t, s, r.piece());
        Map<String, Object> hint = (Map<String, Object>) row(t, s, r.piece()).get("outgoingExchange");
        assertThat(hint).containsEntry("confirmRequired", false).containsEntry("originalOrderNumber", "#O4");
        assertThat(alerts(t)).isEmpty();
        grade(t, s, r.piece(), "restock", null, false);
        assertThat(status(r.piece())).isEqualTo("available");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM return_request_events WHERE request_id = ? " +
            "AND event_type = 'outgoing_piece_returned'", Integer.class, rr)).isZero();
    }

    @Test
    void o5_exchangedRequest_orAGenuineReturnOfTheReplacement_noHint_noAlert() {
        T t = tenant("o5");
        // (a) the old item already came back — the exchange is done; its replacement coming back is a normal return.
        UUID o1 = order(t, "#O5A");
        UUID done = request(t, o1, "exchanged", "replacement");
        R r1 = bostaReplacement(t, o1, "delivered", "delivered");
        jdbc.update("UPDATE exchanges SET return_request_id = ? WHERE id = ?", done, r1.exchange());
        // (b) the customer asked to return the replacement itself: a request on the replacement order holds the piece.
        UUID o2 = order(t, "#O5B");
        UUID live = request(t, o2, "approved", "replacement");
        R r2 = bostaReplacement(t, o2, "delivered", "delivered");
        jdbc.update("UPDATE exchanges SET return_request_id = ? WHERE id = ?", live, r2.exchange());
        UUID own = request(t, r2.order(), "approved", "swap");
        jdbc.update("UPDATE return_requests SET type = 'refund' WHERE id = ?", own);
        item(t, own, r2.piece(), "changed_mind");

        UUID s = session(t);
        scan(t, s, r1.piece());
        scan(t, s, r2.piece());
        assertThat(row(t, s, r1.piece())).doesNotContainKey("outgoingExchange");
        assertThat(row(t, s, r2.piece())).doesNotContainKey("outgoingExchange");
        assertThat(alerts(t)).isEmpty();
        grade(t, s, r1.piece(), "restock", null, false);
        assertThat(status(r1.piece())).isEqualTo("available");
    }

    @Test
    void o6_alertClearsWhenTheRequestEnds() {
        T t = tenant("o6");
        UUID original = order(t, "#O6");
        UUID rr = request(t, original, "approved", "replacement");
        R r = bostaReplacement(t, original, "delivered", "delivered");
        jdbc.update("UPDATE exchanges SET return_request_id = ? WHERE id = ?", rr, r.exchange());
        UUID s = session(t);
        scan(t, s, r.piece());
        assertThat(alerts(t)).hasSize(1);
        jdbc.update("UPDATE return_requests SET status = 'closed', close_reason = 'exchange_failed' WHERE id = ?", rr);
        assertThat(alerts(t)).isEmpty();
    }

    @Test
    void o7_alertRaisedByTheScan_whateverTheGrading_damagedOrNotTheRealPiece() {
        T t = tenant("o7");
        UUID original = order(t, "#O7");
        String old = deliveredPiece(t, original);
        UUID rr = request(t, original, "pickup_booked", "replacement");
        item(t, rr, old, "damaged");
        R damaged = bostaReplacement(t, original, "delivered", "delivered");
        jdbc.update("UPDATE exchanges SET return_request_id = ? WHERE id = ?", rr, damaged.exchange());
        R mismatch = bostaReplacement(t, original, "delivered", "delivered");

        UUID s = session(t);
        assertThat(alerts(t)).isEmpty();
        scan(t, s, damaged.piece());
        assertThat(alerts(t)).as("the scan raises it, nothing graded yet").hasSize(1);

        grade(t, s, damaged.piece(), "damaged", "Torn seam", false);
        assertThat(status(damaged.piece())).isEqualTo("damaged");
        assertThat(alerts(t)).as("Damaged doesn't clear it").hasSize(1);

        scan(t, s, mismatch.piece());
        assertThat(alerts(t)).as("a second new piece, its own alert").hasSize(2);
        grade(t, s, mismatch.piece(), "mismatch", null, false);
        assertThat(row(t, s, mismatch.piece()).get("disposition")).isEqualTo("mismatch");
        assertThat(alerts(t)).as("Not the real piece doesn't clear it").hasSize(2)
            .extracting(a -> a.get("piece_id")).containsExactlyInAnyOrder(damaged.piece(), mismatch.piece());
    }

    // ── k1: no new keys elsewhere ──────────────────────────────────────────────

    @Test
    void k1_ordinaryReturn_noNewKeys() {
        T t = tenant("k1");
        UUID original = order(t, "#K1");
        String piece = deliveredPiece(t, original);
        UUID rr = request(t, original, "approved", "swap");
        jdbc.update("UPDATE return_requests SET type = 'refund' WHERE id = ?", rr);
        item(t, rr, piece, "damaged");
        UUID s = session(t);
        scan(t, s, piece);
        assertThat(row(t, s, piece)).doesNotContainKeys("replacementDefect", "outgoingExchange");
        assertThat(TenantContext.runAs(t.id(), () -> requestService.detail(rr))).doesNotContainKey("replacementCameBack");
        assertThat(eventMeta(piece)).doesNotContain(ReturnGradingHints.META_KEY);
        grade(t, s, piece, "restock", null, false);
    }

    // ── e1: restockConfirmed has disposition()'s entry checks ──────────────────

    @Test
    void e1_restockConfirmed_sameEntryChecksAsDisposition() throws Exception {
        // Shape: public, the same @Transactional isolation as disposition(), the caller's role last.
        java.lang.reflect.Method confirmed = ReturnSessionService.class.getMethod("restockConfirmed",
            UUID.class, String.class, UUID.class, UUID.class, String.class);
        java.lang.reflect.Method plain = ReturnSessionService.class.getMethod("disposition",
            UUID.class, String.class, String.class, String.class, UUID.class, UUID.class, String.class);
        var tx = org.springframework.transaction.annotation.Transactional.class;
        assertThat(confirmed.getAnnotation(tx)).isNotNull();
        assertThat(confirmed.getAnnotation(tx).isolation()).isEqualTo(plain.getAnnotation(tx).isolation());

        T t = tenant("e1");
        T other = tenant("e1x");
        UUID original = order(t, "#E1");
        UUID rr = request(t, original, "approved", "swap");
        jdbc.update("UPDATE return_requests SET type = 'refund' WHERE id = ?", rr);
        String a = deliveredPiece(t, original), b = deliveredPiece(t, original), stray = deliveredPiece(t, original);
        item(t, rr, a, "damaged");
        item(t, rr, b, "damaged");
        UUID s = session(t);
        scan(t, s, a);
        scan(t, s, b);

        // Tenant: no tenant context, or another tenant → refused alike. A piece not in the session → refused alike.
        same(() -> sessions.restockConfirmed(s, a, t.location(), t.owner(), "owner"),
             () -> sessions.disposition(s, a, "restock", null, t.location(), t.owner(), "owner"));
        same(() -> TenantContext.runAs(other.id(), () -> sessions.restockConfirmed(s, a, t.location(), t.owner(), "owner")),
             () -> TenantContext.runAs(other.id(), () -> sessions.disposition(s, a, "restock", null, t.location(), t.owner(), "owner")));
        same(() -> TenantContext.runAs(t.id(), () -> sessions.restockConfirmed(s, stray, t.location(), t.owner(), "owner")),
             () -> TenantContext.runAs(t.id(), () -> sessions.disposition(s, stray, "restock", null, t.location(), t.owner(), "owner")));
        assertThat(status(a)).as("nothing moved").isEqualTo("return_pending_inspection");

        // Role: restock has no role rule on either entry — a worker restocks.
        TenantContext.runAs(t.id(), () -> sessions.restockConfirmed(s, a, t.location(), t.owner(), "worker"));
        assertThat(status(a)).isEqualTo("available");

        // Idempotency: the item isn't pending any more → refused alike, nothing written twice.
        int events = jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE piece_id = ?", Integer.class, a);
        same(() -> TenantContext.runAs(t.id(), () -> sessions.restockConfirmed(s, a, t.location(), t.owner(), "owner")),
             () -> TenantContext.runAs(t.id(), () -> sessions.disposition(s, a, "restock", null, t.location(), t.owner(), "owner")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM piece_events WHERE piece_id = ?", Integer.class, a)).isEqualTo(events);

        // Session not open → refused alike, the pending item stays pending.
        jdbc.update("UPDATE return_sessions SET status = 'closed', closed_at = now() WHERE id = ?", s);
        same(() -> TenantContext.runAs(t.id(), () -> sessions.restockConfirmed(s, b, t.location(), t.owner(), "owner")),
             () -> TenantContext.runAs(t.id(), () -> sessions.disposition(s, b, "restock", null, t.location(), t.owner(), "owner")));
        assertThat(status(b)).isEqualTo("return_pending_inspection");
    }

    /** Both calls throw the same exception class and, for an HTTP error, the same status and reason. */
    private static void same(org.assertj.core.api.ThrowableAssert.ThrowingCallable confirmed,
                             org.assertj.core.api.ThrowableAssert.ThrowingCallable plain) {
        Throwable c = org.assertj.core.api.Assertions.catchThrowable(confirmed);
        Throwable p = org.assertj.core.api.Assertions.catchThrowable(plain);
        assertThat(c).as("restockConfirmed refuses").isNotNull();
        assertThat(p).as("disposition refuses").isNotNull();
        assertThat(c.getClass()).isEqualTo(p.getClass());
        if (c instanceof org.springframework.web.server.ResponseStatusException rc) {
            var rp = (org.springframework.web.server.ResponseStatusException) p;
            assertThat(rc.getStatusCode()).isEqualTo(rp.getStatusCode());
            assertThat(rc.getReason()).isEqualTo(rp.getReason());
        }
    }

    // ── a1: app_user ───────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void a1_appUser_hintsConfirmAndAlertUnderRls_otherTenantSeesNothing() {
        DataSource ds = new TenantAwareDataSource(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
        JdbcTemplate appJdbc = new JdbcTemplate(ds);
        TransactionTemplate appTx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        ReturnSessionService appSessions = new ReturnSessionService(appJdbc, ledger, returnService, shipmentLinkService, Clock.systemUTC());

        T a = tenant("a1a");
        T b = tenant("a1b");
        UUID original = order(a, "#A1");
        String old = deliveredPiece(a, original);
        UUID rr = request(a, original, "pickup_booked", "replacement");
        item(a, rr, old, "damaged");
        R r = bostaReplacement(a, original, "delivered", "delivered");
        jdbc.update("UPDATE exchanges SET return_request_id = ? WHERE id = ?", rr, r.exchange());

        UUID s = TenantContext.runAs(a.id(), () -> appTx.execute(st -> appSessions.createSession(null, a.owner())));
        TenantContext.runAs(a.id(), () -> appTx.execute(st -> appSessions.scan(s, barcode(r.piece()), a.location(), a.owner())));
        TenantContext.runAs(a.id(), () -> appTx.execute(st -> appSessions.scan(s, barcode(old), a.location(), a.owner())));
        Map<String, Object> detail = TenantContext.runAs(a.id(), () -> appTx.execute(st -> appSessions.getSession(s)));
        List<Map<String, Object>> items = (List<Map<String, Object>>) detail.get("items");
        Map<String, Object> newRow = items.stream().filter(i -> r.piece().equals(i.get("piece_id"))).findFirst().orElseThrow();
        Map<String, Object> oldRow = items.stream().filter(i -> old.equals(i.get("piece_id"))).findFirst().orElseThrow();
        assertThat((Map<String, Object>) newRow.get("outgoingExchange")).containsEntry("confirmRequired", true)
            .containsEntry("originalOrderNumber", "#A1").containsEntry("requestReference", reference(rr));
        assertThat((Map<String, Object>) oldRow.get("replacementDefect")).containsEntry("requestReference", reference(rr));
        String needOld = TenantContext.runAs(a.id(), () -> appTx.execute(st ->
            ReturnGradingHints.confirmRequired(appJdbc, a.id(), s, old)));
        String needNew = TenantContext.runAs(a.id(), () -> appTx.execute(st ->
            ReturnGradingHints.confirmRequired(appJdbc, a.id(), s, r.piece())));
        assertThat(needOld).isEqualTo("replacement_damaged");
        assertThat(needNew).isEqualTo("outgoing_exchange_piece");
        assertThat(alerts(a)).hasSize(1);

        // Tenant B, app_user: A's session hints and alert are invisible.
        String needB = TenantContext.runAs(b.id(), () -> appTx.execute(st ->
            ReturnGradingHints.confirmRequired(appJdbc, b.id(), s, r.piece())));
        ReturnGradingHints.Outgoing outB = TenantContext.runAs(b.id(), () -> appTx.execute(st ->
            ReturnGradingHints.outgoing(appJdbc, b.id(), old)));
        Integer metaB = TenantContext.runAs(b.id(), () -> appTx.execute(st -> appJdbc.queryForObject(
            "SELECT count(*) FROM piece_events WHERE (metadata->'outgoing_exchange') IS NOT NULL", Integer.class)));
        assertThat(needB).isNull();
        assertThat(outB).isNull();
        assertThat(metaB).isZero();
        assertThat(alerts(b)).isEmpty();
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private List<Map<String, Object>> alerts(T t) {
        return TenantContext.runAs(t.id(), () -> exceptions.detectAllOpen()).stream()
            .filter(e -> ALERT.equals(e.get("type"))).toList();
    }

    private void grade(T t, UUID s, String piece, String d, String reason, boolean confirm) {
        TenantContext.runAs(t.id(), () -> confirm
            ? sessions.restockConfirmed(s, piece, t.location(), t.owner(), "owner")
            : sessions.disposition(s, piece, d, reason, t.location(), t.owner(), "owner"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> row(T t, UUID s, String piece) {
        Map<String, Object> detail = TenantContext.runAs(t.id(), () -> sessions.getSession(s));
        return ((List<Map<String, Object>>) detail.get("items")).stream()
            .filter(i -> piece.equals(i.get("piece_id"))).findFirst().orElseThrow();
    }

    private UUID session(T t) { return TenantContext.runAs(t.id(), () -> sessions.createSession(null, t.owner())); }

    private void scan(T t, UUID s, String piece) {
        TenantContext.runAs(t.id(), () -> sessions.scan(s, barcode(piece), t.location(), t.owner()));
    }

    private String status(String piece) {
        return jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece);
    }

    private String barcode(String piece) {
        return jdbc.queryForObject("SELECT barcode FROM pieces WHERE id = ?", String.class, piece);
    }

    private String code(String piece) {
        return jdbc.queryForObject("SELECT COALESCE(short_code, barcode) FROM pieces WHERE id = ?", String.class, piece);
    }

    private String number(UUID order) {
        return jdbc.queryForObject("SELECT number FROM orders WHERE id = ?", String.class, order);
    }

    private String reference(UUID rr) {
        return jdbc.queryForObject("SELECT reference FROM return_requests WHERE id = ?", String.class, rr);
    }

    private String returnKind(String piece) {
        return jdbc.queryForObject("SELECT metadata->>'return_kind' FROM piece_events WHERE piece_id = ? " +
            "AND event_type = 'return_received' ORDER BY occurred_at DESC LIMIT 1", String.class, piece);
    }

    private String eventMeta(String piece) {
        return jdbc.queryForObject("SELECT metadata::text FROM piece_events WHERE piece_id = ? " +
            "AND event_type = 'return_received' ORDER BY occurred_at DESC LIMIT 1", String.class, piece);
    }

    private static String newReference() {
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        StringBuilder sb = new StringBuilder("RR-");
        java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
        return sb.toString();
    }

    private UUID order(T t, String number) {
        int k = seq.incrementAndGet();
        return jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, 'cod'::order_payment_method, now()) RETURNING id",
            UUID.class, t.id(), t.store(), "gid://shopify/Order/GH" + k + "-" + t.id(), number);
    }

    /** A delivered shirt on a line of its own of {@code order}, packed allocation. */
    private String deliveredPiece(T t, UUID order) {
        return piece(t, order, "delivered");
    }

    private String piece(T t, UUID order, String status) {
        String piece = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, " +
            "  current_location_id, last_event_at) " +
            "VALUES (?, ?, ?, ?, 'G' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), ?::piece_status, ?, ?, now())",
            piece, t.id(), t.shirt(), "GH-" + piece, piece, status, order, t.location());
        UUID item = UUID.randomUUID();
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?, 1)",
            item, t.id(), order, t.shirt());
        jdbc.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'packed')",
            t.id(), item, piece);
        return piece;
    }

    private UUID request(T t, UUID order, String status, String kind) {
        return jdbc.queryForObject(
            "INSERT INTO return_requests (tenant_id, order_id, type, status, reference, decided_at, exchange_kind) " +
            "VALUES (?, ?, 'exchange', ?::return_request_status, ?, now(), ?) RETURNING id",
            UUID.class, t.id(), order, status, newReference(), kind);
    }

    private void item(T t, UUID request, String piece, String reason) {
        jdbc.update("INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, replacement_variant_id, " +
            "reason_code, item_status, active) VALUES (?, ?, ?, ?, ?, ?, 'awaiting', true)",
            t.id(), request, piece, t.shirt(), t.shirt(), reason);
    }

    /** A Bosta type 30 replacement as ExchangeService.commit leaves it: EXC order, its piece, the forward leg, the row. */
    private R bostaReplacement(T t, UUID original, String legState, String pieceStatus) {
        String awb = String.valueOf(4_966_000_000L + seq.incrementAndGet());
        String raw = "{\"type\": {\"code\": 30, \"value\": \"Exchange\"}}";
        UUID exc = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, now()) RETURNING id",
            UUID.class, t.id(), t.store(), "internal:exchange:" + awb, "EXC-" + awb);
        String piece = piece(t, exc, pieceStatus);
        UUID shipment = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg, raw) " +
            "VALUES (?, ?, 'bosta', ?, ?::shipment_internal_state, 'forward', ?::jsonb) RETURNING id",
            UUID.class, t.id(), exc, awb, legState, raw);
        UUID exchange = jdbc.queryForObject(
            "INSERT INTO exchanges (tenant_id, tracking_number, status, raw, outbound_order_id, outbound_variant_id, " +
            "  matched_order_id, match_method, matched_at) " +
            "VALUES (?, ?, 'matched', ?::jsonb, ?, ?, ?, 'reference', now()) RETURNING id",
            UUID.class, t.id(), awb, raw, exc, t.shirt(), original);
        return new R(exc, piece, shipment, exchange);
    }

    /** A generic (G4b / Lookup) replacement: internal:exchange:rr:<id> order named by the request, a generic leg. */
    private R genericReplacement(T t, UUID request, String legState, String pieceStatus) {
        UUID exc = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, placed_at) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, now()) RETURNING id",
            UUID.class, t.id(), t.store(), "internal:exchange:rr:" + request, "EXC-RR-" + seq.incrementAndGet());
        jdbc.update("UPDATE return_requests SET replacement_order_id = ?, booking_status = 'manual' WHERE id = ?", exc, request);
        String piece = piece(t, exc, pieceStatus);
        String tn = "GEN" + (700_000 + seq.incrementAndGet());
        UUID shipment = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, carrier_name, tracking_number, tracking_key, internal_state, " +
            "  shipment_leg) VALUES (?, ?, 'generic', 'Aramex', ?, ?, ?::shipment_internal_state, 'forward') RETURNING id",
            UUID.class, t.id(), exc, tn, tn, legState);
        jdbc.update("UPDATE tenants SET generic_courier_enabled = true WHERE id = ?", t.id());
        return new R(exc, piece, shipment, null);
    }

    private T tenant(String name) {
        UUID id = UUID.randomUUID(), store = UUID.randomUUID(), owner = UUID.randomUUID(), location = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "Grade " + name);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'disconnected')",
            store, id, "grade-" + name + "-" + id.toString().substring(0, 6) + ".myshopify.com");
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) VALUES (?, ?, 'Owner', ?, 'h', 'owner', true)",
            owner, id, "owner-" + owner + "@test.local");
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Main', true)", location, id);
        UUID p = UUID.randomUUID(), v = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Linen Shirt', 'active')",
            p, id, store, "P-" + p);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'White / M', ?)",
            v, id, p, "V-" + v, "LS-WM-" + id.toString().substring(0, 4));
        return new T(id, store, location, owner, v);
    }
}
