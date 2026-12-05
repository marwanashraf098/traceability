package com.traceability.billing.keep;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.PlanUsage;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.FulfillService;
import com.traceability.inventory.IllegalTransitionException;
import com.traceability.inventory.InventoryLedger;
import com.traceability.inventory.PieceAdjustService;
import com.traceability.inventory.PieceStatus;
import com.traceability.inventory.TransitionContext;
import com.traceability.inventory.VariantStockService;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kashier S7b — "choose what to keep" + plan hold, with the WHOLE app running as app_user (RLS on). Fixtures are written
 * as postgres; every keep step runs through the real {@link PlanKeep} under the tenant's context in an app_user
 * transaction; the owner endpoints are real HTTP with real JWTs. Entitlements' clock is after the paid start date, so a
 * tenant with no paid subscription is on Free (150 pieces, 1 user, 1 location).
 *
 *   k1  default rule: the newest available pieces are held, the count drops to the limit, Shopify claim recorded
 *       skipped (switch off), run / ledger / pieces_held notice; a second run of the same boundary changes nothing
 *   k2  reserved / packed pieces and committed demand are never held: at the main warehouse at most the variant's
 *       available (VariantStockService) — the rest is reported short, never forced
 *   k3  a scan races the hold: the loser (the piece the scan took first) is skipped and the next candidate is held
 *   k4  release after an upgrade: +1 (plan_release) only for pieces whose hold reached Shopify; ambiguous → no +1;
 *       a hold claim never sent → no +1 and the claim closed released_before_sent
 *   k5  users: the scheduling owner is always kept; the others are deactivated (reason plan) and signed out
 *   k6  upgrade: plan-deactivated users come back up to the new limit (owners first); a hand-deactivated user never
 *   k7  locations: not kept → archived (reason plan) with pieces in place, their available pieces held; upgrade
 *       un-archives and releases; a hand-archived location stays archived
 *   k8  past due: the keep step is scheduled 7 days after the move to Free and applied by the keep job only then
 *   k9  switches: dry run logs WOULD HOLD / DEACTIVATE / ARCHIVE and changes nothing; apply off changes nothing
 *   k10 endpoints: owner GET / PUT (manager 403, billing off 404), the lost / destroyed note, a choice honoured at the
 *       boundary (keep N of variant X), stale boundary / another tenant's id → 409
 *   k11 cross-tenant: a keep step touches only its tenant; app_user with no tenant reads none of the new tables
 *   k12 a held piece: pick scan refuses PLAN_HELD (EN + AR); no ledger edge to reserved / transfer / sold / on hold;
 *       Lookup can't adjust it; it is not in VariantStockService's available
 *
 * Revert checks (docs/PROGRESS.md, S7b): plan_held in PieceStatus.COUNTS_TOWARD_LIMIT → k1 red; the main-warehouse
 * available cap dropped from PlanKeep.candidates → k2 red; releaseVerdict ignoring the claim status → k4 red; the
 * hand-deactivated filter (deactivated_reason = 'plan') dropped → k6 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class PlanKeepHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    /** Billing is on ONLY for these tenants — any other tenant is "billing off". */
    static final List<UUID> BILLED = IntStream.range(0, 40).mapToObj(i -> UUID.randomUUID()).toList();
    static final AtomicInteger NEXT = new AtomicInteger();
    static final AtomicInteger SEQ = new AtomicInteger();

    /** After every paid start date of the fixtures (signups dated 2026-11-01 → start 2026-12-10). */
    static final Clock AFTER_START = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC);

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
        r.add("traced.billing.tenants", () -> BILLED.stream().map(UUID::toString).collect(Collectors.joining(",")));
        r.add("traced.billing.kashier.mode", () -> "test");
        r.add("traced.billing.kashier.test.merchant-id", () -> "MID-TEST-1");
        r.add("traced.billing.kashier.test.payment-api-key", () -> "test-payment-api-key-fixture");
        r.add("traced.billing.kashier.test.secret-key", () -> "ksk_test_fixture");
        r.add("traced.billing.kashier.server-webhook-url", () -> "https://app.example.test/api/v1/billing/kashier/webhook");
        r.add("traced.billing.kashier.merchant-redirect-url", () -> "https://app.example.test/billing/return");
        r.add("traced.billing.keep.apply-enabled", () -> "true");
        r.add("traced.billing.keep.dry-run", () -> "false");
        r.add("traced.billing.notices.enabled", () -> "true");
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired Entitlements entitlements;
    @Autowired PlanKeep keep;
    @Autowired FulfillService fulfill;
    @Autowired PieceAdjustService adjust;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    DriverManagerDataSource ownerDs;
    TransactionTemplate tx;

    record T(UUID tenant, UUID owner, UUID main, UUID store, UUID variant) {}

    @BeforeAll
    void setup() {
        ownerDs = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(ownerDs);
        tx = new TransactionTemplate(txm);
    }

    @BeforeEach
    void clock() {
        entitlements.setClock(AFTER_START);
        keep.setSwitches(true, false);
    }

    @AfterEach
    void restore() {
        entitlements.setClock(Clock.systemUTC());
        keep.setSwitches(true, false);
        TenantContext.clear();
    }

    // ── k1: default rule ────────────────────────────────────────────────────────

    @Test
    void k1_defaultRule_holdsNewest_countDropsToLimit_runLedgerNotice_onceOnly() {
        T t = tenant();
        List<String> ids = pieces(t, t.variant(), 160, "available", t.main());   // ids.get(159) is the newest

        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k1", null);
        assertThat(o.status()).isEqualTo("applied");
        assertThat(o.heldPieces()).isEqualTo(10);
        assertThat(heldIds(t)).as("the 10 newest").containsExactlyInAnyOrderElementsOf(ids.subList(150, 160));
        assertThat(asTenant(t, () -> PlanUsage.count(appJdbc, t.tenant(), PlanUsage.PIECES)))
            .as("plan_held leaves the limit count").isEqualTo(150L);
        assertThat(asTenant(t, () -> new VariantStockService(appJdbc).computeAll().get(t.variant()).available()))
            .as("held pieces aren't sellable stock").isEqualTo(150L);

        Map<String, Object> run = pg.queryForMap("SELECT * FROM billing_keep_runs WHERE tenant_id = ?", t.tenant());
        assertThat(run).containsEntry("status", "applied").containsEntry("trigger", "cancel").containsEntry("held_pieces", 10);
        Map<String, Object> claim = pg.queryForMap("SELECT * FROM plan_hold_shopify_syncs WHERE tenant_id = ?", t.tenant());
        assertThat(claim).containsEntry("status", "skipped").containsEntry("reason", PlanHoldShopifySyncReasons.HOLD_OFF);
        assertThat(pg.queryForList("SELECT type FROM billing_events WHERE tenant_id = ?", String.class, t.tenant()))
            .contains("plan_keep_applied");
        assertThat(pg.queryForList("SELECT kind FROM billing_notices WHERE tenant_id = ?", String.class, t.tenant()))
            .containsExactly("pieces_held");
        assertThat(pg.queryForObject("SELECT count(*) FROM piece_events WHERE tenant_id = ? AND event_type = 'plan_hold' "
            + "AND metadata->>'keep_run_id' = ?", Long.class, t.tenant(), run.get("id").toString())).isEqualTo(10L);

        PlanKeep.Outcome again = settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k1", null);
        assertThat(again.anything()).as("the same boundary runs once").isFalse();
        assertThat(heldIds(t)).hasSize(10);
    }

    // ── k2: never committed ─────────────────────────────────────────────────────

    @Test
    void k2_reservedAndCommittedNeverHeld_cappedAtVariantAvailable_restShort() {
        T t = tenant();
        pieces(t, t.variant(), 160, "available", t.main());
        UUID order = selfPickupOrder(t);
        UUID line = orderItem(t, order, t.variant(), 160);
        List<String> reserved = pieces(t, t.variant(), 5, "reserved", t.main());
        for (String p : reserved) allocate(t, line, p);
        // counted 165 (160 available + 5 reserved) → 15 over Free's 150; committed demand 160 − 5 allocated = 155 →
        // VariantStockService available = 160 − 155 = 5: at most 5 can be held.
        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k2", null);
        assertThat(o.heldPieces()).isEqualTo(5);
        assertThat(pg.queryForList("SELECT status::text FROM pieces WHERE id = ANY(?)", String.class,
            (Object) reserved.toArray(new String[0]))).containsOnly("reserved");
        Map<String, Object> run = pg.queryForMap("SELECT details::text AS d FROM billing_keep_runs WHERE tenant_id = ?", t.tenant());
        assertThat(json(run.get("d").toString()).path("short").asInt()).isEqualTo(10);
        assertThat(asTenant(t, () -> new VariantStockService(appJdbc).computeAll().get(t.variant()).available()))
            .as("the committed demand still has its pieces").isZero();
    }

    // ── k3: race ────────────────────────────────────────────────────────────────

    @Test
    void k3_scanRacesTheHold_loserSkipped_nextCandidateHeld() throws Exception {
        T t = tenant();
        List<String> ids = pieces(t, t.variant(), 155, "available", t.main());
        String newest = ids.get(154);
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (Connection scan = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres")) {
            scan.setAutoCommit(false);
            try (PreparedStatement ps = scan.prepareStatement("UPDATE pieces SET status = 'reserved' WHERE id = ?")) {
                ps.setString(1, newest);
                ps.executeUpdate();
            }
            Future<PlanKeep.Outcome> f = ex.submit(() -> settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k3", null));
            // Wait until the keep step is blocked on the scan's row lock — then the scan commits first.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (pg.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                    + "AND query LIKE 'UPDATE pieces%'", Long.class) == 0) {
                assertThat(System.nanoTime()).as("keep step never reached the scanned piece").isLessThan(deadline);
                Thread.onSpinWait();
            }
            scan.commit();
            PlanKeep.Outcome o = f.get(30, TimeUnit.SECONDS);
            assertThat(o.heldPieces()).as("still 5 held — the next candidate took the loser's place").isEqualTo(5);
        } finally {
            ex.shutdownNow();
        }
        assertThat(heldIds(t)).doesNotContain(newest).containsExactlyInAnyOrderElementsOf(ids.subList(149, 154));
        assertThat(pg.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, newest)).isEqualTo("reserved");
    }

    // ── k4: release +1 only for pushed holds ────────────────────────────────────

    @Test
    void k4_release_plusOneOnlyForPushedHolds_ambiguousNone_unsentClosed() throws Exception {
        T pushed = tenant(), ambiguous = tenant(), unsent = tenant();
        for (T t : List.of(pushed, ambiguous, unsent)) {
            pieces(t, t.variant(), 154, "available", t.main());
            assertThat(settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k4", null).heldPieces()).isEqualTo(4);
        }
        List<String> pushedHeld = heldIds(pushed);
        // Pushed claim listing 2 of the 4 held pieces (the other 2 were left out of the push — never counted).
        pg.update("UPDATE plan_hold_shopify_syncs SET status = 'pushed', reason = NULL, pushed_at = now(), "
            + "send_started_at = now(), piece_ids = ?::jsonb WHERE tenant_id = ?",
            M.writeValueAsString(pushedHeld.subList(0, 2)), pushed.tenant());
        pg.update("UPDATE plan_hold_shopify_syncs SET status = 'failed_ambiguous', reason = NULL, send_started_at = now(), "
            + "piece_ids = ?::jsonb WHERE tenant_id = ?", M.writeValueAsString(heldIds(ambiguous)), ambiguous.tenant());
        pg.update("UPDATE plan_hold_shopify_syncs SET status = 'queued', reason = NULL, piece_ids = ?::jsonb "
            + "WHERE tenant_id = ?", M.writeValueAsString(heldIds(unsent)), unsent.tenant());

        for (T t : List.of(ambiguous, unsent, pushed)) {
            upgradeTo(t, "pro");
            PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_UPGRADE, "upgrade:" + UUID.randomUUID(), null);
            assertThat(o.releasedPieces()).isEqualTo(4);
            assertThat(heldIds(t)).isEmpty();
        }
        // +1 claims (async, after commit): exactly the 2 pushed pieces.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (releaseClaims(pushed).size() < 2 && System.nanoTime() < deadline) Thread.sleep(50);
        assertThat(releaseClaims(pushed)).hasSize(2)
            .allMatch(id -> id.startsWith(pushedHeld.get(0)) || id.startsWith(pushedHeld.get(1)));
        assertThat(releaseClaims(ambiguous)).as("a hold that may or may not have landed → no +1").isEmpty();
        assertThat(releaseClaims(unsent)).as("a hold never sent → no +1").isEmpty();
        assertThat(pg.queryForMap("SELECT status, reason FROM plan_hold_shopify_syncs WHERE tenant_id = ?", unsent.tenant()))
            .containsEntry("status", "skipped").containsEntry("reason", "released_before_sent");
        assertThat(pg.queryForObject("SELECT status FROM plan_hold_shopify_syncs WHERE tenant_id = ?", String.class,
            ambiguous.tenant())).isEqualTo("failed_ambiguous");
        assertThat(pg.queryForList("SELECT kind FROM billing_notices WHERE tenant_id = ? ORDER BY created_at", String.class,
            pushed.tenant())).containsExactly("pieces_held", "plan_restored");
    }

    // ── k5 / k6: users ──────────────────────────────────────────────────────────

    @Test
    void k5_users_schedulingOwnerKept_othersDeactivatedAndSignedOut() {
        T t = tenant();
        UUID owner2 = user(t, "Owner two", "owner", "2026-11-05T10:00:00Z");
        UUID manager = user(t, "Manager", "manager", "2026-11-06T10:00:00Z");
        UUID worker = user(t, "Worker", "worker", "2026-11-07T10:00:00Z");
        UUID token = refreshToken(t, manager);
        refreshToken(t, worker);

        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_SCHEDULED_CHANGE, "scheduled_change:k5", owner2);
        assertThat(o.deactivatedUsers()).isEqualTo(3);
        assertThat(activeUsers(t)).containsExactly(owner2);
        assertThat(pg.queryForList("SELECT deactivated_reason FROM users WHERE tenant_id = ? AND NOT active", String.class,
            t.tenant())).hasSize(3).containsOnly("plan");
        assertThat(pg.queryForMap("SELECT revoked_at, revoked_reason FROM refresh_tokens WHERE id = ?", token))
            .containsEntry("revoked_reason", "user_deactivated").extractingByKey("revoked_at").isNotNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM refresh_tokens WHERE tenant_id = ? AND revoked_at IS NULL",
            Long.class, t.tenant())).isZero();
        // No scheduling owner → the oldest owner is kept.
        T u = tenant();
        user(u, "Owner two", "owner", "2026-11-05T10:00:00Z");
        settle(u, PlanKeep.TRIGGER_CANCEL, "cancel:k5", null);
        assertThat(activeUsers(u)).containsExactly(u.owner());
    }

    @Test
    void k6_upgrade_reactivatesPlanDeactivatedUpToLimit_neverHandDeactivated() {
        T t = tenant();
        UUID manager = user(t, "Manager", "manager", "2026-11-06T10:00:00Z");
        UUID worker = user(t, "Worker", "worker", "2026-11-07T10:00:00Z");
        UUID hand = user(t, "Left", "worker", "2026-11-08T10:00:00Z");
        pg.update("UPDATE users SET active = false WHERE id = ?", hand);            // deactivated by hand, no reason
        settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k6", null);
        assertThat(activeUsers(t)).containsExactly(t.owner());

        upgradeTo(t, "plus");                                                        // 2 users
        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_UPGRADE, "upgrade:" + UUID.randomUUID(), null);
        assertThat(o.reactivatedUsers()).isEqualTo(1);
        assertThat(activeUsers(t)).hasSize(2).contains(t.owner());

        upgradeTo(t, "max");                                                         // unlimited
        settle(t, PlanKeep.TRIGGER_UPGRADE, "upgrade:" + UUID.randomUUID(), null);
        assertThat(activeUsers(t)).containsExactlyInAnyOrder(t.owner(), manager, worker);
        assertThat(pg.queryForMap("SELECT active, deactivated_reason FROM users WHERE id = ?", hand))
            .containsEntry("active", false).containsEntry("deactivated_reason", null);
        assertThat(pg.queryForList("SELECT deactivated_reason FROM users WHERE tenant_id = ? AND active", String.class,
            t.tenant())).containsOnlyNulls();
    }

    // ── k7: locations ───────────────────────────────────────────────────────────

    @Test
    void k7_locations_archivedWithPiecesInPlace_heldThere_upgradeRestores_handArchivedStays() {
        T t = tenant();
        UUID shop = location(t, "Shop", null);
        UUID old = location(t, "Old shop", "2026-11-10T10:00:00Z");                  // archived by hand
        List<String> atShop = pieces(t, t.variant(), 3, "available", shop);
        String damaged = pieces(t, t.variant(), 1, "damaged", shop).get(0);
        pieces(t, t.variant(), 20, "available", t.main());

        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k7", null);
        assertThat(o.archivedLocations()).isEqualTo(1);
        assertThat(pg.queryForMap("SELECT archived_at, archive_reason FROM locations WHERE id = ?", shop))
            .containsEntry("archive_reason", "plan").extractingByKey("archived_at").isNotNull();
        assertThat(heldIds(t)).containsExactlyInAnyOrderElementsOf(atShop);
        assertThat(pg.queryForObject("SELECT current_location_id FROM pieces WHERE id = ?", UUID.class, atShop.get(0)))
            .as("pieces stay where they are").isEqualTo(shop);
        assertThat(pg.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, damaged)).isEqualTo("damaged");

        upgradeTo(t, "pro");                                                         // 3 locations
        PlanKeep.Outcome r = settle(t, PlanKeep.TRIGGER_UPGRADE, "upgrade:" + UUID.randomUUID(), null);
        assertThat(r.unarchivedLocations()).isEqualTo(1);
        assertThat(r.releasedPieces()).isEqualTo(3);
        assertThat(pg.queryForMap("SELECT archived_at, archive_reason FROM locations WHERE id = ?", shop))
            .containsEntry("archived_at", null).containsEntry("archive_reason", null);
        assertThat(pg.queryForObject("SELECT archived_at IS NOT NULL FROM locations WHERE id = ?", Boolean.class, old))
            .as("hand-archived stays").isTrue();
        assertThat(heldIds(t)).isEmpty();
    }

    // ── k8: past due + 7 days ───────────────────────────────────────────────────

    @Test
    void k8_pastDue_keepStepScheduledSevenDaysAfterTheMove_appliedOnlyThen() {
        T t = tenant();
        pieces(t, t.variant(), 152, "available", t.main());
        Instant moved = Instant.now();
        asTenant(t, () -> { keep.scheduleAfterFree(t.tenant(), OffsetDateTime.now().minusDays(3), moved); return null; });
        Map<String, Object> run = pg.queryForMap("SELECT status, due_at FROM billing_keep_runs WHERE tenant_id = ?", t.tenant());
        assertThat(run).containsEntry("status", "pending");
        assertThat(((java.sql.Timestamp) run.get("due_at")).toInstant()).isCloseTo(moved.plus(Duration.ofDays(7)),
            org.assertj.core.api.Assertions.within(2, java.time.temporal.ChronoUnit.SECONDS));

        PlanKeepJob job = new PlanKeepJob(keep, appJdbc, ownerDs, txm);
        job.setClock(Clock.fixed(moved.plus(Duration.ofDays(6)), ZoneOffset.UTC));
        job.runDue();
        assertThat(heldIds(t)).as("not yet").isEmpty();
        job.setClock(Clock.fixed(moved.plus(Duration.ofDays(7)).plusSeconds(60), ZoneOffset.UTC));
        job.runDue();
        assertThat(heldIds(t)).hasSize(2);
        assertThat(pg.queryForObject("SELECT status FROM billing_keep_runs WHERE tenant_id = ?", String.class, t.tenant()))
            .isEqualTo("applied");
    }

    // ── k9: switches ────────────────────────────────────────────────────────────

    @Test
    void k9_dryRunLogsAndChangesNothing_applyOffChangesNothing(CapturedOutput out) {
        T t = tenant();
        pieces(t, t.variant(), 160, "available", t.main());
        user(t, "Worker", "worker", "2026-11-07T10:00:00Z");
        keep.setSwitches(true, true);
        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k9", null);
        assertThat(o.status()).isEqualTo("dry_run");
        assertThat(out.getAll()).contains("plan keep DRY RUN tenant=" + t.tenant())
            .contains("WOULD HOLD pieces=10").contains("WOULD DEACTIVATE users=1").contains("WOULD ARCHIVE locations=0");
        assertThat(heldIds(t)).isEmpty();
        assertThat(activeUsers(t)).hasSize(2);
        assertThat(pg.queryForMap("SELECT status, held_pieces FROM billing_keep_runs WHERE tenant_id = ?", t.tenant()))
            .containsEntry("status", "dry_run").containsEntry("held_pieces", 10);
        assertThat(pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ?", Long.class,
            t.tenant())).isZero();

        T u = tenant();
        pieces(u, u.variant(), 160, "available", u.main());
        keep.setSwitches(false, false);
        assertThat(settle(u, PlanKeep.TRIGGER_CANCEL, "cancel:k9", null).anything()).isFalse();
        assertThat(heldIds(u)).isEmpty();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_keep_runs WHERE tenant_id = ?", Long.class, u.tenant())).isZero();
    }

    // ── k10: endpoints ──────────────────────────────────────────────────────────

    @Test
    void k10_endpoints_viewChoiceHonouredAtBoundary_refusals() {
        T t = tenant();
        UUID y = variant(t, "Hoodie", "L");
        List<String> xs = pieces(t, t.variant(), 100, "available", t.main());
        List<String> ys = pieces(t, y, 60, "available", t.main());
        pieces(t, t.variant(), 3, "lost", t.main());
        OffsetDateTime end = activeCancelling(t, "plus");
        UUID manager = user(t, "Manager", "manager", "2026-11-06T10:00:00Z");

        ResponseEntity<String> res = send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep", null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode v = json(res.getBody());
        String key = v.path("boundary").path("key").asText();
        assertThat(key).isEqualTo(PlanKeep.periodEndKey(PlanKeep.TRIGGER_CANCEL, end.toInstant()));
        assertThat(v.path("boundary").path("planCode").asText()).isEqualTo("free");
        assertThat(v.path("limits").path("pieces").asInt()).isEqualTo(150);
        assertThat(v.path("pieces").path("counted").asInt()).isEqualTo(163);
        assertThat(v.path("pieces").path("lostDestroyed").asInt()).isEqualTo(3);
        assertThat(v.path("users").get(0).path("id").asText()).isEqualTo(t.owner().toString());
        assertThat(v.path("users").get(0).path("locked").asBoolean()).isTrue();
        assertThat(send(t, manager, "manager", HttpMethod.GET, "/api/v1/billing/keep", null).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);

        // Keep all 100 of X, 47 of Y: the 13 over the limit are Y's newest.
        String body = "{\"boundaryKey\":\"" + key + "\",\"userIds\":[\"" + t.owner() + "\"],\"locationIds\":[\"" + t.main()
            + "\"],\"pieces\":{\"" + t.variant() + "\":100,\"" + y + "\":47}}";
        ResponseEntity<String> put = send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/billing/keep", body);
        assertThat(put.getStatusCode()).as(put.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(put.getBody()).path("chosen").asBoolean()).isTrue();
        assertThat(pg.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'billing_keep_choice' AND actor_user_id = ?",
            Long.class, t.owner())).isEqualTo(1L);

        // Refusals.
        ResponseEntity<String> stale = send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/billing/keep",
            body.replace(key, "cancel:1"));
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(stale.getBody()).path("code").asText()).isEqualTo("KEEP_BOUNDARY_CHANGED");
        T other = tenant();
        ResponseEntity<String> foreign = send(t, t.owner(), "owner", HttpMethod.PUT, "/api/v1/billing/keep",
            body.replace(t.owner().toString(), other.owner().toString()));
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(foreign.getBody()).path("code").asText()).isEqualTo("KEEP_INVALID_CHOICE");

        // The boundary: the cancel ends the period (Free) — the choice is honoured.
        pg.update("UPDATE billing_subscriptions SET state = 'free', plan_code = 'free', mode = NULL, "
            + "cancel_at_period_end = false, cancel_requested_at = NULL, cancel_source = NULL WHERE tenant_id = ?", t.tenant());
        PlanKeep.Outcome o = settle(t, PlanKeep.TRIGGER_CANCEL, key, t.owner());
        assertThat(o.heldPieces()).isEqualTo(13);
        assertThat(heldIds(t)).containsExactlyInAnyOrderElementsOf(ys.subList(47, 60)).doesNotContainAnyElementsOf(xs);

        // Billing off for a tenant → 404 before anything.
        T off = tenantWithId(UUID.randomUUID());
        assertThat(send(off, off.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep", null).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── k11: cross-tenant ───────────────────────────────────────────────────────

    @Test
    void k11_crossTenant_onlyItsOwnTenant_noTenantReadsNothing() {
        T a = tenant(), b = tenant();
        pieces(a, a.variant(), 155, "available", a.main());
        pieces(b, b.variant(), 155, "available", b.main());
        settle(a, PlanKeep.TRIGGER_CANCEL, "cancel:k11", null);
        assertThat(heldIds(a)).hasSize(5);
        assertThat(heldIds(b)).as("tenant B untouched").isEmpty();
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_keep_runs WHERE tenant_id = ?", Long.class, b.tenant())).isZero();

        Long seen = tx.execute(s -> appJdbc.queryForObject("SELECT (SELECT count(*) FROM billing_keep_runs) "
            + "+ (SELECT count(*) FROM billing_keep_selections) + (SELECT count(*) FROM plan_hold_shopify_syncs)", Long.class));
        assertThat(seen).as("app_user with no tenant reads nothing").isZero();
        Long fromB = asTenant(b, () -> appJdbc.queryForObject("SELECT count(*) FROM billing_keep_runs", Long.class));
        assertThat(fromB).isZero();
        Long fromA = asTenant(a, () -> appJdbc.queryForObject("SELECT count(*) FROM billing_keep_runs", Long.class));
        assertThat(fromA).as("positive control").isEqualTo(1L);

        // The endpoint, whole app as app_user: each owner sees only its own users / locations / variants.
        activeCancelling(a, "plus");
        activeCancelling(b, "plus");
        String viewB = send(b, b.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep", null).getBody();
        String viewA = send(a, a.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep", null).getBody();
        assertThat(viewB).as("B's own view (positive control)").contains(b.owner().toString(), b.variant().toString());
        assertThat(viewB).doesNotContain(a.owner().toString(), a.main().toString(), a.variant().toString());
        assertThat(viewA).contains(a.owner().toString(), a.variant().toString())
            .doesNotContain(b.owner().toString(), b.main().toString(), b.variant().toString());
    }

    // ── k12: a held piece ───────────────────────────────────────────────────────

    @Test
    void k12_heldPiece_pickScanRefuses_noLedgerEdgeOut_lookupCannotAdjust() {
        T t = tenant();
        List<String> ids = pieces(t, t.variant(), 151, "available", t.main());
        settle(t, PlanKeep.TRIGGER_CANCEL, "cancel:k12", null);
        String held = ids.get(150);
        assertThat(heldIds(t)).containsExactly(held);

        UUID order = selfPickupOrder(t);
        orderItem(t, order, t.variant(), 1);
        String barcode = pg.queryForObject("SELECT barcode FROM pieces WHERE id = ?", String.class, held);
        FulfillService.ScanResult r = asTenant(t, () -> fulfill.scan(order, barcode, t.owner()));
        assertThat(r.success()).isFalse();
        assertThat(r.code()).isEqualTo("PLAN_HELD");
        assertThat(r.message()).isEqualTo("Held by your plan — upgrade to sell it");
        assertThat(r.messageAr()).isEqualTo(FulfillService.PLAN_HELD_AR);

        InventoryLedger ledger = new InventoryLedger(appJdbc);
        for (PieceStatus to : List.of(PieceStatus.RESERVED, PieceStatus.PACKED, PieceStatus.OUT_ON_TRANSFER,
                PieceStatus.SOLD, PieceStatus.ON_HOLD, PieceStatus.DAMAGED, PieceStatus.VOIDED)) {
            assertThatThrownBy(() -> asTenant(t, () -> {
                ledger.transition(held, PieceStatus.PLAN_HELD, to, "x", null, new TransitionContext(null, null, null, null, null));
                return null;
            })).as("plan_held → " + to).isInstanceOf(IllegalTransitionException.class);
        }
        for (String to : List.of("available", "lost", "destroyed", "damaged")) {
            assertThatThrownBy(() -> asTenant(t, () -> {
                adjust.adjustPiece(held, to, "other", "test", t.owner());
                return null;
            })).as("Lookup adjust → " + to).isInstanceOf(PlanKeepException.class);
        }
        assertThat(pg.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, held)).isEqualTo("plan_held");
        assertThat(Set.copyOf(PieceStatus.NOT_COUNTED_TOWARD_LIMIT)).contains(PieceStatus.PLAN_HELD);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    PlanKeep.Outcome settle(T t, String trigger, String key, UUID owner) {
        return asTenant(t, () -> keep.settle(t.tenant(), trigger, key, owner));
    }

    <R> R asTenant(T t, Supplier<R> s) {
        return TenantContext.runAs(t.tenant(), () -> tx.execute(st -> s.get()));
    }

    T tenant() {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()));
    }

    T tenantWithId(UUID tenant) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "S7b " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, created_at) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true, '2026-11-01T10:00:00Z')", owner, tenant,
            "owner-" + owner + "@test.local");
        UUID main = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (?, ?, 'Main Warehouse', true, true)", main, tenant);
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', now() + interval '1000 hours')",
            store, tenant, "s7b-" + tenant.toString().substring(0, 8) + ".myshopify.com");
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
            product, tenant, store, "gid://shopify/Product/" + product);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M', ?)",
            variant, tenant, product, "gid://shopify/ProductVariant/" + variant, "SKU-" + variant.toString().substring(0, 8));
        // A store that left its paid plan: the Free subscription row (the boundary just switched it).
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version) VALUES (?, 'free', 'free', 'month', 1)", tenant);
        return new T(tenant, owner, main, store, variant);
    }

    UUID variant(T t, String productTitle, String title) {
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, ?)",
            product, t.tenant(), t.store(), "gid://shopify/Product/" + product, productTitle);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, ?, ?)",
            variant, t.tenant(), product, "gid://shopify/ProductVariant/" + variant, title, "SKU-" + variant.toString().substring(0, 8));
        return variant;
    }

    /** {@code n} pieces, oldest first (created_at one second apart, all in the past). */
    List<String> pieces(T t, UUID variant, int n, String status, UUID location) {
        List<String> ids = new ArrayList<>();
        int base = SEQ.getAndAdd(n);
        for (int i = 0; i < n; i++) ids.add(String.format("01PLANKEEP%016d", base + i));
        pg.update("""
            INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at,
                                created_at)
            SELECT x, ?, ?, 'S7B-' || x, 'K' || substr(md5(x), 1, 9), ?::piece_status, ?, now(),
                   now() - interval '30 days' + (ord * interval '1 second') + (? * interval '1 second')
              FROM unnest(?::text[]) WITH ORDINALITY AS u(x, ord)
            """, t.tenant(), variant, status, location, base, ids.toArray(new String[0]));
        return ids;
    }

    List<String> heldIds(T t) {
        return pg.queryForList("SELECT id FROM pieces WHERE tenant_id = ? AND status = 'plan_held'", String.class, t.tenant());
    }

    List<UUID> activeUsers(T t) {
        return pg.queryForList("SELECT id FROM users WHERE tenant_id = ? AND active", UUID.class, t.tenant());
    }

    List<String> releaseClaims(T t) {
        return pg.queryForList("SELECT trigger_id FROM shopify_inventory_adjustments WHERE tenant_id = ? "
            + "AND trigger_type = 'plan_release'", String.class, t.tenant());
    }

    UUID user(T t, String name, String role, String createdAt) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active, created_at) "
            + "VALUES (?, ?, ?, ?, 'h', ?::user_role, true, ?::timestamptz)", id, t.tenant(), name,
            role + "-" + id + "@test.local", role, createdAt);
        return id;
    }

    UUID refreshToken(T t, UUID user) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO refresh_tokens (id, tenant_id, user_id, token_hash, expires_at) "
            + "VALUES (?, ?, ?, ?, now() + interval '30 days')", id, t.tenant(), user, "hash-" + id);
        return id;
    }

    UUID location(T t, String name, String archivedAt) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, archived_at) VALUES (?, ?, ?, ?::timestamptz)",
            id, t.tenant(), name, archivedAt);
        return id;
    }

    UUID selfPickupOrder(T t) {
        UUID id = UUID.randomUUID();
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, is_self_pickup, placed_at) "
            + "VALUES (?, ?, ?, ?, ?, 'new', true, now())", id, t.tenant(), t.store(), "gid://shopify/Order/" + id,
            "#K" + SEQ.incrementAndGet());
        return id;
    }

    UUID orderItem(T t, UUID order, UUID variant, int qty) {
        return pg.queryForObject("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, ?) "
            + "RETURNING id", UUID.class, t.tenant(), order, variant, qty);
    }

    void allocate(T t, UUID orderItem, String piece) {
        pg.update("INSERT INTO allocations (tenant_id, order_item_id, piece_id, status) VALUES (?, ?, ?, 'active')",
            t.tenant(), orderItem, piece);
    }

    /** Move the tenant's subscription to an active paid {@code plan} (monthly). */
    void upgradeTo(T t, String plan) {
        pg.update("UPDATE billing_subscriptions SET state = 'active', plan_code = ?, interval = 'month', "
            + "plan_version = 1, mode = 'test', current_period_start = now(), current_period_end = now() + interval '30 days', "
            + "anchor_at = now() WHERE tenant_id = ?", plan, t.tenant());
    }

    /** An active subscription on {@code plan} set to cancel at its period end; returns the period end. */
    OffsetDateTime activeCancelling(T t, String plan) {
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).plusDays(10).withNano(0);
        pg.update("""
            UPDATE billing_subscriptions SET state = 'active', plan_code = ?, interval = 'month', plan_version = 1,
                   mode = 'test', current_period_start = ?, current_period_end = ?, anchor_at = ?,
                   cancel_at_period_end = true, cancel_requested_at = now(), cancel_source = 'owner'
             WHERE tenant_id = ?
            """, plan, end.minusDays(30), end, end.minusDays(30), t.tenant());
        return end;
    }

    ResponseEntity<String> send(T t, UUID user, String role, HttpMethod method, String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(jwt.issueAccessToken(user, t.tenant(), role));
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(String s) {
        try {
            return M.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + s, e);
        }
    }

    /** The reason PlanHoldShopifySync records while its Shopify switch is off. */
    static final class PlanHoldShopifySyncReasons {
        static final String HOLD_OFF = com.traceability.inventory.PlanHoldShopifySync.SHOPIFY_HOLD_OFF;
    }
}
