package com.traceability.billing.freegate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.keep.PlanKeep;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.IllegalTransitionException;
import com.traceability.inventory.InventoryLedger;
import com.traceability.inventory.PieceStatus;
import com.traceability.inventory.PlanHoldShopifySync;
import com.traceability.inventory.TransitionContext;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Plan keep, 2026-12-10 — every non-kept location is archived at the keep step and Traced resolves the blockers itself
 * (LocationBlockers): the Free gate's confirm (r1–r6) and a paid-plan downgrade at the period end (d1). Whole app as
 * app_user.
 * <ul>
 *   <li>r1 a preparing transfer → cancelled at confirm, scanned pieces back at their source (event reason free_gate)</li>
 *   <li>r2 a live bazar → ended at confirm; a leftover scanned back is held on arrival; a deleted draft blocks nothing</li>
 *   <li>r3 a transfer in transit TO a non-kept location → untouched, held on arrival</li>
 *   <li>r4 a bring-back FROM a non-kept location to the kept one → untouched, received normally</li>
 *   <li>r5 pay after confirm → restored; the cancelled transfer / ended bazar stay so</li>
 *   <li>r7 a bring-back being prepared → cancelled, its piece moved out there again (transferred_out)</li>
 *   <li>r6 the owner's transfer / bazar calls are 423 while gated (the filter's exceptions are gone)</li>
 *   <li>d1 Pro → Plus with a preparing transfer and a running bazar: the keep panel lets the owner untick them; the
 *       switch archives both, cancels the transfer, ends the bazar; a leftover is held on arrival</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlanKeepAutoResolveHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static final List<UUID> BILLED = IntStream.range(0, 60).mapToObj(i -> UUID.randomUUID()).toList();
    static final UUID EXEMPT = UUID.fromString("e0000000-0000-0000-0000-00000000f001");
    static final AtomicInteger NEXT = new AtomicInteger();
    static final AtomicInteger SEQ = new AtomicInteger();
    static final String SCOPES = "read_orders,write_inventory,read_products,write_locations,read_locations";

    static {
        POSTGRES.start();
        try (var c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.billing.enabled", () -> "false");
        List<UUID> billed = new ArrayList<>(BILLED);
        billed.add(EXEMPT);
        r.add("traced.billing.tenants", () -> billed.stream().map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.exempt-tenants", EXEMPT::toString);
        r.add("traced.billing.free-gate.enabled", () -> "true");
        r.add("traced.billing.free-gate.hide-delay-days", () -> "7");
        r.add("traced.billing.keep.plan-hold-shopify-enabled", () -> "true");
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired FreeGates gates;
    @Autowired FreeGateSettings settings;
    @Autowired Entitlements entitlements;
    @Autowired PlanKeep keep;
    @Autowired PlanHoldShopifySync holdSync;
    @Autowired JdbcTemplate appJdbc;
    @org.springframework.beans.factory.annotation.Value("${shopify.client-id}") String shopifyClientId;
    @org.springframework.beans.factory.annotation.Value("${shopify.client-secret}") String shopifyClientSecret;
    @Autowired PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopify;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    TransactionTemplate tx;

    record T(UUID tenant, UUID owner, UUID manager, UUID worker, UUID main, UUID store, UUID variant, UUID receipt,
             String traced) {}

    @BeforeAll
    void setup() {
        pg = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
        tx = new TransactionTemplate(txm);
    }

    @BeforeEach
    void before() {
        Mockito.reset(shopify, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
        settings.setEnabled(true);
        settings.setHideDelayDays(7);
        holdSync.setEnabled(true);
        now(Instant.now());
    }

    @AfterEach
    void after() {
        settings.setEnabled(true);
        gates.setClock(Clock.systemUTC());
        entitlements.setClock(Clock.systemUTC());
        TenantContext.clear();
    }

    void now(Instant at) {
        Clock c = Clock.fixed(at, ZoneOffset.UTC);
        gates.setClock(c);
        entitlements.setClock(c);
    }

    @Autowired com.traceability.inventory.TransferService transfers;

    // ── r: the gate resolves the blockers itself (2026-12-10) ────────────────────

    /** A transfer being prepared: step 2 says what Traced does, Continue / confirm never blocked; confirm cancels it. */
    @Test
    void r1_gate_preparingTransfer_cancelledAtConfirm_piecesBackAtSource() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        List<String> p = pieces(t, t.variant(), 2, "available");
        UUID transfer = prepared(t, showroom, p);
        JsonNode view = json(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null).getBody());
        assertThat(view.has("locationsBlocked")).isFalse();
        JsonNode row = rowById(view.path("locations"), showroom);
        JsonNode b = row.path("blockers").get(0);
        assertThat(b.path("kind").asText()).isEqualTo("preparing_transfer");
        assertThat(b.path("transferId").asText()).isEqualTo(transfer.toString());
        assertThat(b.path("textEn").asText()).startsWith("Traced will cancel the transfer being prepared");
        assertThat(b.path("textAr").asText()).isNotBlank();
        assertThat(view.path("confirm").path("actions").get(0).path("textEn").asText())
            .isEqualTo("Cancels 1 transfer being prepared (2 pieces)");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transfer))
            .isEqualTo("cancelled");
        assertThat(pg.queryForObject("SELECT archive_reason FROM locations WHERE id = ?", String.class, showroom))
            .isEqualTo("plan");
        for (String id : p) {
            assertThat(status(id)).isEqualTo("available");
            assertThat(pg.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, id))
                .isEqualTo(t.main());
            JsonNode meta = json(pg.queryForObject("SELECT metadata::text FROM piece_events WHERE piece_id = ? "
                + "AND event_type = 'removed_from_transfer'", String.class, id));
            assertThat(meta.path("reason").asText()).isEqualTo("free_gate");
            assertThat(meta.path("keep_run_id").asText()).isNotBlank();
            assertThat(meta.path("transfer_id").asText()).isEqualTo(transfer.toString());
        }
        assertThat(pg.queryForObject("SELECT count(*) FROM transfer_pieces WHERE transfer_id = ?", Integer.class,
            transfer)).isZero();
    }

    /**
     * A running bazar: ended at confirm (no actor), its transfer reconciling, the location archived; a piece scanned
     * back from it is held on arrival (its own keep run, Shopify left for hide time). The zamalek case — a DELETED
     * draft bazar — is no blocker at all.
     */
    @Test
    void r2_gate_liveBazar_endedAtConfirm_leftoversHeldOnArrival_deletedDraftNoBlocker() {
        T t = tenant(null);
        UUID zamalek = location(t, "Zamalek bazar");
        UUID old = location(t, "Old bazar");
        List<String> p = pieces(t, t.variant(), 2, "available");
        UUID transfer = liveBazar(t, zamalek, "Zamalk", p);
        deletedDraft(t, old);
        JsonNode view = json(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null).getBody());
        JsonNode b = rowById(view.path("locations"), zamalek).path("blockers");
        assertThat(b.size()).isEqualTo(1);
        assertThat(b.get(0).path("kind").asText()).isEqualTo("bazar_live");
        assertThat(b.get(0).path("textEn").asText()).isEqualTo("Traced will end the bazar “Zamalk” — unsold pieces stay there, held.");
        assertThat(rowById(view.path("locations"), old).has("blockers")).as("a deleted draft blocks nothing").isFalse();
        assertThat(view.path("confirm").path("actions").get(0).path("textEn").asText()).isEqualTo("Ends bazar “Zamalk”");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT status FROM bazar_events WHERE location_id = ?", String.class, zamalek))
            .isEqualTo("ended");
        assertThat(pg.queryForObject("SELECT ended_by IS NULL FROM bazar_events WHERE location_id = ?", Boolean.class,
            zamalek)).isTrue();
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transfer))
            .isEqualTo("reconciling");
        for (UUID l : List.of(zamalek, old)) {
            assertThat(pg.queryForObject("SELECT archive_reason FROM locations WHERE id = ?", String.class, l))
                .isEqualTo("plan");
        }
        assertThat(status(p.get(0))).as("unsold: still out at the bazar").isEqualTo("out_on_transfer");
        inTenant(t, () -> transfers.reconcileScanBackForBazar(transfer, "FG-" + p.get(0), t.owner(), "crid-r2"));
        assertThat(status(p.get(0))).isEqualTo("plan_held");
        assertThat(status(p.get(1))).isEqualTo("out_on_transfer");
        assertThat(pg.queryForObject("SELECT trigger FROM billing_keep_runs WHERE tenant_id = ? AND boundary_key = ?",
            String.class, t.tenant(), "arrival:" + transfer + ":" + p.get(0))).isEqualTo("free_gate");
        assertThat(pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ?", Integer.class,
            t.tenant())).as("before hide time: Shopify untouched").isZero();
    }

    /** In transit TO a non-kept location: untouched at confirm, received later, held on arrival. */
    @Test
    void r3_gate_inTransitTo_heldOnArrival() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        List<String> p = pieces(t, t.variant(), 1, "available");
        UUID transfer = prepared(t, showroom, p);
        inTenant(t, () -> { transfers.markSent(transfer, t.owner()); return null; });
        JsonNode view = json(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null).getBody());
        JsonNode b = rowById(view.path("locations"), showroom).path("blockers").get(0);
        assertThat(b.path("kind").asText()).isEqualTo("in_transit_to");
        assertThat(view.path("confirm").path("actions").get(0).path("textEn").asText())
            .isEqualTo("Holds 1 piece on the way to Showroom when they're received");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transfer)).isEqualTo("sent");
        inTenant(t, () -> { transfers.beginReconcile(transfer, t.owner()); return null; });
        inTenant(t, () -> transfers.reconcileScanBack(transfer, "FG-" + p.get(0), "good", t.owner()));
        assertThat(status(p.get(0))).isEqualTo("plan_held");
    }

    /** A transfer into the kept location (a bring-back from a non-kept one): received normally, never held. */
    @Test
    void r4_gate_inTransitFromNonKeptToKept_untouched() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        List<String> p = pieces(t, t.variant(), 1, "transferred_out", showroom);
        UUID back = inTenant(t, () -> transfers.createTransfer("showroom", t.main(), null, null, t.owner(),
            "relocate_return", showroom));
        inTenant(t, () -> transfers.returnScanOut(back, "FG-" + p.get(0), t.owner()));
        inTenant(t, () -> { transfers.markSent(back, t.owner()); return null; });
        JsonNode view = json(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null).getBody());
        JsonNode b = rowById(view.path("locations"), showroom).path("blockers").get(0);
        assertThat(b.path("kind").asText()).isEqualTo("in_transit_from");
        assertThat(view.path("confirm").path("actions").size()).as("nothing to do for it").isZero();
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        inTenant(t, () -> { transfers.beginReconcile(back, t.owner()); return null; });
        inTenant(t, () -> transfers.reconcileScanBack(back, "FG-" + p.get(0), "good", t.owner()));
        assertThat(status(p.get(0))).isEqualTo("available");
    }

    /** Pay now after confirm: locations back, holds released; the cancelled transfer and the ended bazar stay so. */
    @Test
    void r5_payAfterConfirm_restores_butCancelledAndEndedStay() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        UUID zamalek = location(t, "Zamalek bazar");
        UUID transfer = prepared(t, showroom, pieces(t, t.variant(), 1, "available"));
        List<String> bz = pieces(t, t.variant(), 1, "available");
        UUID bazarTransfer = liveBazar(t, zamalek, "Zamalk", bz);
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        inTenant(t, () -> transfers.reconcileScanBackForBazar(bazarTransfer, "FG-" + bz.get(0), t.owner(), "crid-r5"));
        assertThat(status(bz.get(0))).isEqualTo("plan_held");
        pay(t, "pro");
        for (UUID l : List.of(showroom, zamalek)) {
            assertThat(pg.queryForObject("SELECT archived_at IS NULL FROM locations WHERE id = ?", Boolean.class, l))
                .isTrue();
        }
        assertThat(status(bz.get(0))).isEqualTo("available");
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transfer))
            .isEqualTo("cancelled");
        assertThat(pg.queryForObject("SELECT status FROM bazar_events WHERE location_id = ?", String.class, zamalek))
            .isEqualTo("ended");
    }

    /** The owner's transfer / bazar exceptions are gone from the 423 filter: step 2 never sends them there. */
    @Test
    void r6_ownerTransferAndBazarCalls_are423WhileGated() {
        T t = tenant(null);
        UUID transfer = prepared(t, location(t, "Showroom"), List.of());
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/transfers", null).getStatusCode().value())
            .isEqualTo(423);
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/transfers/" + transfer + "/cancel", "{}")
            .getStatusCode().value()).isEqualTo(423);
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/bazar-events", null).getStatusCode().value())
            .isEqualTo(423);
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/bazar-events/" + UUID.randomUUID() + "/end",
            "{}").getStatusCode().value()).isEqualTo(423);
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/locations", null).getStatusCode().value())
            .isEqualTo(200);
    }

    /** A bring-back being prepared from a non-kept location: cancelled; its piece is moved out there again, not available. */
    @Test
    void r7_gate_preparingBringBack_pieceBackToTransferredOut() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        List<String> p = pieces(t, t.variant(), 1, "transferred_out", showroom);
        UUID back = inTenant(t, () -> transfers.createTransfer("showroom", t.main(), null, null, t.owner(),
            "relocate_return", showroom));
        inTenant(t, () -> transfers.returnScanOut(back, "FG-" + p.get(0), t.owner()));
        assertThat(status(p.get(0))).isEqualTo("out_on_transfer");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, back))
            .isEqualTo("cancelled");
        assertThat(status(p.get(0))).isEqualTo("transferred_out");
        assertThat(pg.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, p.get(0)))
            .isEqualTo(showroom);
    }

    // ── d: a paid-plan downgrade at the period end resolves them the same way ────

    /**
     * Pro → Plus (1 location) with a transfer being prepared at Showroom and a running bazar at Zamalek. Before the
     * switch the Settings › Billing keep panel lets the owner untick both (not locked) and says what Traced will do;
     * at the switch both are archived, the transfer cancelled (pieces back, reason plan), the bazar ended.
     */
    @Test
    void d1_proToPlus_preparingTransferAndLiveBazar_resolvedAtTheSwitch() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        UUID zamalek = location(t, "Zamalek bazar");
        List<String> sp = pieces(t, t.variant(), 2, "available");
        UUID transfer = prepared(t, showroom, sp);
        List<String> bz = pieces(t, t.variant(), 1, "available");
        UUID bazarTransfer = liveBazar(t, zamalek, "Zamalk", bz);
        pg.update("""
            UPDATE billing_subscriptions SET state = 'active', plan_code = 'pro', interval = 'month', plan_version = 1,
                   mode = 'test', current_period_start = now() - interval '25 days',
                   current_period_end = now() + interval '5 days', anchor_at = now() - interval '25 days',
                   downgraded_at = NULL, scheduled_plan_code = 'plus', scheduled_interval = 'month',
                   scheduled_plan_version = 1, scheduled_at = now() WHERE tenant_id = ?""", t.tenant());
        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        JsonNode panel = json(res.getBody());
        for (UUID l : List.of(showroom, zamalek)) {
            JsonNode row = rowById(panel.path("locations"), l);
            assertThat(row.has("locked")).as("busy is no longer locked").isFalse();
            assertThat(row.path("blockers").get(0).path("textEn").asText()).startsWith("Traced will");
        }
        assertThat(rowById(panel.path("locations"), t.main()).path("locked").asBoolean()).isTrue();
        // The switch date: the subscription moves to Plus, then the keep step (same transaction in production).
        pg.update("UPDATE billing_subscriptions SET plan_code = 'plus', scheduled_plan_code = NULL, "
            + "scheduled_interval = NULL, scheduled_plan_version = NULL, scheduled_at = NULL, current_period_start = now(), "
            + "current_period_end = now() + interval '30 days' WHERE tenant_id = ?", t.tenant());
        keep.setSwitches(true, false);
        try {
            PlanKeep.Outcome o = inTenant(t, () -> keep.settle(t.tenant(), PlanKeep.TRIGGER_SCHEDULED_CHANGE,
                "scheduled_change:d1:" + t.tenant(), t.owner()));
            assertThat(o.archivedLocations()).isEqualTo(2);
        } finally {
            keep.setSwitches(false, true);
        }
        for (UUID l : List.of(showroom, zamalek)) {
            assertThat(pg.queryForObject("SELECT archive_reason FROM locations WHERE id = ?", String.class, l))
                .isEqualTo("plan");
        }
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transfer))
            .isEqualTo("cancelled");
        for (String id : sp) {
            assertThat(status(id)).isEqualTo("available");
            assertThat(json(pg.queryForObject("SELECT metadata::text FROM piece_events WHERE piece_id = ? "
                + "AND event_type = 'removed_from_transfer'", String.class, id)).path("reason").asText()).isEqualTo("plan");
        }
        assertThat(pg.queryForObject("SELECT status FROM bazar_events WHERE location_id = ?", String.class, zamalek))
            .isEqualTo("ended");
        assertThat(pg.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, bazarTransfer))
            .isEqualTo("reconciling");
        // The bazar's leftover comes home later: held on arrival, Shopify claimed at once (not a Free gate run).
        inTenant(t, () -> transfers.reconcileScanBackForBazar(bazarTransfer, "FG-" + bz.get(0), t.owner(), "crid-d1"));
        assertThat(status(bz.get(0))).isEqualTo("plan_held");
        assertThat(pg.queryForObject("SELECT trigger FROM billing_keep_runs WHERE tenant_id = ? AND boundary_key = ?",
            String.class, t.tenant(), "arrival:" + bazarTransfer + ":" + bz.get(0))).isEqualTo("scheduled_change");
        assertThat(pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ?", Integer.class,
            t.tenant())).as("claimed at once (skipped: no Shopify location)").isEqualTo(1);
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    /** A round-trip transfer main → {@code destination}, preparing, with {@code pieces} scanned on. */
    UUID prepared(T t, UUID destination, List<String> pieces) {
        UUID id = inTenant(t, () -> transfers.createTransfer("showroom", destination, null, null, t.owner()));
        for (String p : pieces) {
            var r = inTenant(t, () -> transfers.scanOut(id, "FG-" + p, t.owner()));
            assertThat(r.success()).as(String.valueOf(r.code())).isTrue();
        }
        return id;
    }

    /** A live bazar at {@code location}: its transfer sent with {@code pieces} on it. */
    UUID liveBazar(T t, UUID location, String name, List<String> pieces) {
        UUID transfer = inTenant(t, () -> transfers.createBazarTransfer(location, t.owner()));
        for (String p : pieces) {
            var r = inTenant(t, () -> transfers.scanOutForBazar(transfer, "FG-" + p, t.owner(), false));
            assertThat(r.success()).as(String.valueOf(r.code())).isTrue();
        }
        inTenant(t, () -> { transfers.markSentForBazar(transfer, t.owner()); return null; });
        pg.update("INSERT INTO bazar_events (tenant_id, name, starts_on, ends_on, location_id, transfer_id, status, "
            + "created_by, started_at) VALUES (?, ?, current_date, current_date + 1, ?, ?, 'live', ?, now())", t.tenant(), name, location,
            transfer, t.owner());
        return transfer;
    }

    /** A draft bazar that was deleted (status stays 'draft', deleted_at set; its transfer cancelled). */
    void deletedDraft(T t, UUID location) {
        UUID transfer = inTenant(t, () -> transfers.createBazarTransfer(location, t.owner()));
        pg.update("UPDATE transfers SET status = 'cancelled', cancelled_at = now() WHERE id = ?", transfer);
        pg.update("INSERT INTO bazar_events (tenant_id, name, starts_on, ends_on, location_id, transfer_id, status, "
            + "created_by, deleted_at, deleted_by) VALUES (?, 'Old', current_date, current_date, ?, ?, 'draft', ?, now(), ?)",
            t.tenant(), location, transfer, t.owner(), t.owner());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    T tenant(String unused) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), null);
    }

    T tenantWithId(UUID tenant, String shopLocation) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "Gate " + tenant.toString().substring(0, 6));
        UUID owner = user(tenant, "Owner", "owner", "2026-11-01T10:00:00Z");
        UUID manager = user(tenant, "Mona", "manager", "2026-11-02T10:00:00Z");
        UUID worker = user(tenant, "Walid", "worker", "2026-11-03T10:00:00Z");
        UUID main = UUID.randomUUID();
        String shop = "gate-" + tenant.toString().substring(0, 8) + ".myshopify.com";
        String traced = shopLocation == null ? null : "gid://shopify/Location/" + shop;
        pg.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, "
            + "shopify_sync_status, created_at) VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, ?, "
            + "'2026-11-01T10:00:00Z')", main, tenant, traced, traced == null ? "unsynced" : "linked");
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at, access_token_scopes) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', "
            + "now() + interval '1000 hours', ?)", store, tenant, shop, SCOPES);
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
            product, tenant, store, "gid://shopify/Product/" + product);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) "
            + "VALUES (?, ?, ?, ?, 'M', ?, ?)", variant, tenant, product, "gid://shopify/ProductVariant/" + variant,
            "SKU-" + variant.toString().substring(0, 8), "gid://shopify/InventoryItem/" + variant);
        UUID receipt = UUID.randomUUID();
        pg.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, tenant, owner, main);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, downgraded_at) "
            + "VALUES (?, 'free', 'free', 'month', 1, now())", tenant);
        T t = new T(tenant, owner, manager, worker, main, store, variant, receipt, traced);
        if (traced != null) {
            pg.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, "
                + "trigger_type, trigger_id, payload, status, created_at) VALUES (?, ?, ?, ?, 4, 'initial_seed', 'seed', "
                + "'{}'::jsonb, 'applied', now() - interval '1 hour')", tenant, UUID.randomUUID(), variant, main);
            countedVariant(t, variant);
        }
        return t;
    }

    /** Billing-on, Shopify linked and counting at the main warehouse; pieces' arrivals reached Shopify. */
    T linkedTenant() {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), "linked");
    }

    void countedVariant(T t, UUID variant) {
        if (t.traced() == null) return;
        pg.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, "
            + "trigger_type, trigger_id, payload, status) VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, '{}'::jsonb, "
            + "'applied')", t.tenant(), UUID.randomUUID(), variant, t.main(), t.receipt().toString());
    }

    UUID user(UUID tenant, String name, String role, String createdAt) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, pin_code, created_at) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, 'x', ?::timestamptz)", id, tenant, name,
            role + "-" + id + "@test.local", role, createdAt);
        return id;
    }

    UUID variant(T t, String productTitle, String title) {
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, ?)",
            product, t.tenant(), t.store(), "gid://shopify/Product/" + product, productTitle);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, shopify_inventory_item_id) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)", variant, t.tenant(), product, "gid://shopify/ProductVariant/" + variant,
            title, "SKU-" + variant.toString().substring(0, 8), "gid://shopify/InventoryItem/" + variant);
        return variant;
    }

    List<String> pieces(T t, UUID variant, int n, String status) {
        return pieces(t, variant, n, status, t.main());
    }

    /** {@code n} pieces, oldest first (created one second apart, in the past), received on the tenant's receipt. */
    List<String> pieces(T t, UUID variant, int n, String status, UUID location) {
        List<String> ids = new ArrayList<>();
        int base = SEQ.getAndAdd(n);
        for (int i = 0; i < n; i++) ids.add(String.format("01FREEGATE%016d", base + i));
        pg.update("""
            INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at,
                                created_at, receipt_id)
            SELECT x, ?, ?, 'FG-' || x, 'G' || substr(md5(x), 1, 9), ?::piece_status, ?, now(),
                   now() - interval '30 days' + (ord * interval '1 second') + (? * interval '1 second'), ?
              FROM unnest(?::text[]) WITH ORDINALITY AS u(x, ord)
            """, t.tenant(), variant, status, location, base, t.receipt(), ids.toArray(new String[0]));
        return ids;
    }

    String code(String pieceId) {
        return pg.queryForObject("SELECT short_code FROM pieces WHERE id = ?", String.class, pieceId);
    }

    String status(String pieceId) {
        return pg.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, pieceId);
    }

    UUID location(T t, String name) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, ?)", id, t.tenant(), name);
        return id;
    }

    UUID openTransfer(T t, UUID destination) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO transfers (id, tenant_id, transfer_type, source_location_id, destination_location_id, "
            + "status, created_by) VALUES (?, ?, 'showroom', ?, ?, 'sent', ?)", id, t.tenant(), t.main(), destination,
            t.owner());
        return id;
    }

    UUID order(T t) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, is_self_pickup, placed_at) "
            + "VALUES (?, ?, ?, ?, ?, 'new', true, now())", id, t.tenant(), t.store(), "gid://shopify/Order/" + id,
            "#G" + SEQ.incrementAndGet());
        return id;
    }

    UUID orderItem(T t, UUID order, UUID variant) {
        return pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1) "
            + "RETURNING id", UUID.class, t.tenant(), order, variant);
    }

    void allocate(T t, UUID orderItem, String piece) {
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'active')",
            t.tenant(), orderItem, piece);
    }

    UUID refreshToken(T t, UUID user) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO refresh_tokens (id, tenant_id, user_id, token_hash, expires_at) "
            + "VALUES (?, ?, ?, ?, now() + interval '30 days')", id, t.tenant(), user, "hash-" + id);
        return id;
    }

    UUID subId(T t) {
        return pg.queryForObject("SELECT id FROM billing_subscriptions WHERE tenant_id = ?", UUID.class, t.tenant());
    }

    void writer(T t, java.util.function.Function<BillingSubscriptionWriter, Boolean> op) {
        Boolean moved = inTenant(t, () -> op.apply(new BillingSubscriptionWriter(appJdbc)));
        assertThat(moved).isTrue();
    }

    void upgradeTo(T t, String plan) {
        pg.update("UPDATE billing_subscriptions SET state = 'active', plan_code = ?, interval = 'month', "
            + "plan_version = 1, mode = 'test', current_period_start = now(), current_period_end = now() + interval '30 days', "
            + "anchor_at = now(), downgraded_at = NULL WHERE tenant_id = ?", plan, t.tenant());
    }

    /** Pay now: the subscription becomes active (the writer's job in checkout) and the upgrade keep hook restores. */
    void pay(T t, String plan) {
        upgradeTo(t, plan);
        inTenant(t, () -> keep.afterUpgrade(t.tenant()));
    }

    String runDue(T t) {
        return inTenant(t, () -> gates.runDue(t.tenant()));
    }

    void awaitSync(T t, String want) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            List<String> s = pg.queryForList("SELECT status FROM plan_hold_shopify_syncs WHERE tenant_id = ? "
                + "ORDER BY created_at DESC", String.class, t.tenant());
            if (!s.isEmpty() && want.equals(s.get(0))) return;
            Thread.sleep(25);
        }
        throw new AssertionError("plan hold sync never reached " + want + ": " + pg.queryForList(
            "SELECT status || ' ' || coalesce(reason, '') FROM plan_hold_shopify_syncs WHERE tenant_id = ?", String.class,
            t.tenant()));
    }

    int releaseClaims(T t) {
        return pg.queryForObject("SELECT count(*) FROM shopify_inventory_adjustments WHERE tenant_id = ? "
            + "AND trigger_type = 'plan_release'", Integer.class, t.tenant());
    }

    <R> R inTenant(T t, Supplier<R> body) {
        return TenantContext.runAs(t.tenant(), () -> tx.execute(s -> body.get()));
    }

    JsonNode picker(T t) {
        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep/pieces", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    JsonNode scan(T t, String code, String mode) {
        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/billing/keep/pieces/scan",
            "{\"code\":\"" + code + "\",\"mode\":\"" + mode + "\"}");
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    ResponseEntity<String> tick(T t, UUID variant, boolean keep) {
        return send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/billing/keep/pieces/variants/" + variant,
            "{\"keep\":" + keep + "}");
    }

    ResponseEntity<String> confirm(T t, boolean ack) {
        return send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/free-gate/confirm",
            "{\"acknowledged\":" + ack + "}");
    }

    static JsonNode variantRow(JsonNode view, UUID variant) {
        for (JsonNode v : view.path("variants")) if (variant.toString().equals(v.path("variantId").asText())) return v;
        throw new AssertionError("no variant row " + variant);
    }

    static JsonNode rowById(JsonNode rows, UUID id) {
        for (JsonNode r : rows) if (id.toString().equals(r.path("id").asText())) return r;
        throw new AssertionError("no row " + id);
    }

    String state(T t, UUID user, String role) {
        JsonNode g = me(t, user, role).path(FreeGates.ME_KEY);
        return g.isMissingNode() ? null : g.path("state").asText();
    }

    JsonNode me(T t, UUID user, String role) {
        ResponseEntity<String> res = send(t, user, role, HttpMethod.GET, "/api/v1/me", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json(res.getBody());
    }

    ResponseEntity<String> send(T t, UUID user, String role, HttpMethod method, String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(user, t.tenant(), role));
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(String s) {
        try {
            return M.readTree(s == null ? "{}" : s);
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + s, e);
        }
    }
}
