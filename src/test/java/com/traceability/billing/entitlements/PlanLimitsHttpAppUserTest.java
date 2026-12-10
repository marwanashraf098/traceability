package com.traceability.billing.entitlements;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.billing.recovery.BillingNoticeEmail;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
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
import org.springframework.boot.test.web.server.LocalServerPort;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kashier S6b — plan limits end to end with the WHOLE app running as app_user (RLS on): pieces at receiving finalize
 * (409 + the receipt stays open, two finalizes at 149 / 150 → exactly one), users (new only; a tablet sign-in adds
 * nothing; bazar "Add seller" of an existing worker never blocked), locations (archive, limit, cross-tenant), Analytics /
 * Bazar POS by plan (403 PLAN_FEATURE_LOCKED), the exemptions (before the paid start date, billing off, demo, review),
 * enforced off / dry run (nothing refused, one WOULD BLOCK line), never-blocked operations while over, /me's keys, the
 * 80 % / 100 % notices with the 70 % re-arm.
 *
 * Revert checks (docs/PROGRESS.md, Kashier S6b): the guard's advisory lock removed → r2 red; the finalize check moved
 * after batchReceive (or dropped) → r1 red; return lines counted as adding → r6 red; the exempt rule removed → e3 red;
 * the dry run refusing → d1 red; the archive's counted-pieces check removed → l2 red; the archived filter dropped from the
 * location count → l3 red; the analytics filter removed → a1 red; the sweep's re-arm removed → n2 red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class PlanLimitsHttpAppUserTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    /** Billing is on ONLY for these tenants (BillingRollout's list) — any other tenant is "billing off". */
    static final List<UUID> BILLED = IntStream.range(0, 40).mapToObj(i -> UUID.randomUUID()).toList();
    static final AtomicInteger NEXT = new AtomicInteger();

    /** After every paid start date of the fixtures (signups dated 2026-11-01 → start 2026-12-10). */
    static final Clock AFTER_START = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC);

    static {
        POSTGRES.start();
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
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
        r.add("shopify.app-url", () -> "https://app.example.test");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JwtService jwt;
    @Autowired Entitlements entitlements;
    @Autowired EntitlementSettings settings;
    @Autowired EntitlementGuard guard;
    @Autowired JdbcTemplate appJdbc;
    @Autowired PlanLimitNotices planNotices;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    static final ObjectMapper M = new ObjectMapper();
    JdbcTemplate pg;
    PlanUsageSweepJob sweepJob;

    record T(UUID tenant, UUID owner, UUID main, UUID variant) {}

    @BeforeAll
    void setup() {
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        pg = new JdbcTemplate(owner);
        sweepJob = new PlanUsageSweepJob(planNotices, settings, owner, txm);
    }

    @BeforeEach
    void enforce() {
        settings.setForTest(true, false, false);
        entitlements.setClock(AFTER_START);
    }

    @AfterEach
    void restore() {
        settings.setForTest(false, true, false);
        entitlements.setClock(Clock.systemUTC());
    }

    // ── pieces at receiving ─────────────────────────────────────────────────────

    @Test
    void r1_free_receivingOnePastTheLimit_409_receiptStaysOpen_thenFewerGoesThrough() {
        T t = tenant(null);
        pieces(t, 149, "available");
        UUID receipt = receipt(t);
        UUID line = line(t, receipt, 2);

        ResponseEntity<String> res = finalize(t, receipt);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("PIECE_LIMIT_REACHED");
        assertThat(b.path("message_en").asText()).contains("150");
        assertThat(b.path("message_ar").asText()).isNotBlank();
        assertThat(b.path("details").path("dimension").asText()).isEqualTo("pieces");
        assertThat(b.path("details").path("limit").asInt()).isEqualTo(150);
        assertThat(b.path("details").path("counted").asInt()).isEqualTo(149);
        assertThat(b.path("details").path("adding").asInt()).isEqualTo(2);
        assertThat(b.path("details").path("remaining").asInt()).isEqualTo(1);
        assertThat(status(receipt)).isEqualTo("open");
        assertThat(pieceCount(t)).isEqualTo(149);

        assertThat(send(HttpMethod.PUT, "/api/v1/receiving/sessions/" + receipt + "/lines/" + line, owner(t),
            "{\"quantity\":1}").getStatusCode().is2xxSuccessful()).isTrue();
        ResponseEntity<String> ok = finalize(t, receipt);
        assertThat(ok.getStatusCode()).as(ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(pieceCount(t)).isEqualTo(150);
        assertThat(status(receipt)).isEqualTo("finalized");
    }

    @Test
    void r2_twoConcurrentFinalizesAt149Of150_exactlyOneSucceeds() throws Exception {
        T t = tenant(null);
        pieces(t, 149, "available");
        UUID a = receipt(t);
        line(t, a, 1);
        UUID b = receipt(t);
        line(t, b, 1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<String>>> fs = new ArrayList<>();
            for (UUID r : List.of(a, b)) {
                fs.add(pool.submit(() -> {
                    go.await();
                    return finalize(t, r);
                }));
            }
            go.countDown();
            List<HttpStatus> codes = new ArrayList<>();
            for (var f : fs) codes.add((HttpStatus) f.get().getStatusCode());
            assertThat(codes).containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
        } finally {
            pool.shutdownNow();
        }
        assertThat(pieceCount(t)).isEqualTo(150);
    }

    /**
     * The lock itself, deterministically: A checks (149 + 1 fits) and adds its piece but hasn't committed; B's check
     * must WAIT for A (the tenant's piece-limit lock), then count 150 and refuse. Without the lock B counts 149 and
     * passes at once.
     */
    @Test
    void r2b_theSecondCheckWaitsForTheFirstToCommit() throws Exception {
        T t = tenant(null);
        pieces(t, 149, "available");
        var tx = new org.springframework.transaction.support.TransactionTemplate(txm);
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(() -> com.traceability.tenancy.TenantContext.runAs(t.tenant(), () -> tx.execute(st -> {
                guard.checkPieces(t.tenant(), EntitlementGuard.RECEIVING_FINALIZE, 1);
                appJdbc.update("""
                    INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at)
                    VALUES ('R2BPIECE0000000000000000AA', ?, ?, 'S6B-R2B', 'QR2B', 'available'::piece_status, ?, now())
                    """, t.tenant(), t.variant(), t.main());
                checked.countDown();
                try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                return null;
            })));
            assertThat(checked.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Future<Object> b = pool.submit(() -> com.traceability.tenancy.TenantContext.runAs(t.tenant(), () -> tx.execute(st -> {
                try {
                    guard.checkPieces(t.tenant(), EntitlementGuard.RECEIVING_FINALIZE, 1);
                    return "passed";
                } catch (EntitlementException e) {
                    return e.code().name();
                }
            })));
            assertThatThrownBy(() -> b.get(700, java.util.concurrent.TimeUnit.MILLISECONDS))
                .as("B must wait for A's lock").isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            a.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(b.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("PIECE_LIMIT_REACHED");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void r3_addLine_warnsOnlyPastTheLimit() {
        T t = tenant(null);
        pieces(t, 140, "available");
        UUID receipt = receipt(t);
        JsonNode under = json(send(HttpMethod.POST, "/api/v1/receiving/sessions/" + receipt + "/lines", owner(t),
            "{\"variantId\":\"" + t.variant() + "\",\"quantity\":5}"));
        assertThat(under.has("lineId")).isTrue();
        assertThat(under.has("pieceLimitWarning")).isFalse();
        ResponseEntity<String> over = send(HttpMethod.POST, "/api/v1/receiving/sessions/" + receipt + "/lines", owner(t),
            "{\"variantId\":\"" + t.variant() + "\",\"quantity\":6}");
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode w = json(over).path("pieceLimitWarning");
        assertThat(w.path("code").asText()).isEqualTo("PIECE_LIMIT_REACHED");
        assertThat(w.path("adding").asInt()).isEqualTo(11);
        assertThat(w.path("counted").asInt()).isEqualTo(140);
        assertThat(w.path("refusing").asBoolean()).isTrue();
    }

    @Test
    void r4_piecesThatLeftCustodyDoNotCount_everyCountedStatusDoes() {
        T t = tenant(null);
        pieces(t, 100, "delivered");
        pieces(t, 10, "sold");
        pieces(t, 10, "voided");
        pieces(t, 10, "lost");
        pieces(t, 10, "damaged");
        pieces(t, 119, "available");
        UUID receipt = receipt(t);
        line(t, receipt, 1);
        assertThat(usage(t).path("pieces").path("used").asInt()).isEqualTo(139);   // available + lost + damaged
        assertThat(finalize(t, receipt).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(usage(t).path("pieces").path("used").asInt()).isEqualTo(140);
    }

    @Test
    void r5_proPlan_higherLimit() {
        T t = tenant("pro");
        pieces(t, 149, "available");
        UUID receipt = receipt(t);
        line(t, receipt, 20);
        assertThat(finalize(t, receipt).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(usage(t).path("pieces").path("limit").asInt()).isEqualTo(5000);
    }

    @Test
    void r6_returnLinesNeverCountAsAdding_overTheLimitStillFinalizes() {
        T t = tenant(null);
        pieces(t, 150, "available");
        UUID order = order(t);
        UUID receipt = receipt(t);
        pg.update("INSERT INTO receipt_lines (id, tenant_id, receipt_id, variant_id, quantity, return_order_id, return_source) "
            + "VALUES (?, ?, ?, ?, 1, ?, ?)", UUID.randomUUID(), t.tenant(), receipt, t.variant(), order,
            "shipment:" + UUID.randomUUID());
        ResponseEntity<String> res = finalize(t, receipt);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(pieceCount(t)).isEqualTo(151);
    }

    // ── exemptions ──────────────────────────────────────────────────────────────

    @Test
    void e1_beforeThePaidStartDate_unlimited() {
        T t = tenant(null);
        entitlements.setClock(Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC));
        pieces(t, 150, "available");
        UUID receipt = receipt(t);
        line(t, receipt, 5);
        assertThat(finalize(t, receipt).getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode u = usage(t);
        assertThat(u.path("source").asText()).isEqualTo("before_paid_start");
        assertThat(u.path("pieces").path("limit").isNull()).isTrue();
    }

    @Test
    void e2_billingOffForTheTenant_unlimited() {
        T t = tenantWithId(UUID.randomUUID(), null);   // not in BILLED
        pieces(t, 150, "available");
        UUID receipt = receipt(t);
        line(t, receipt, 5);
        assertThat(finalize(t, receipt).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"Second\"}").getStatusCode())
            .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void e3_demoAndReviewTenants_unlimited_evenWhenListed() {
        T demo = tenant(null);
        pg.update("UPDATE tenants SET is_demo = true WHERE id = ?", demo.tenant());
        pieces(demo, 150, "available");
        UUID r1 = receipt(demo);
        line(demo, r1, 5);
        assertThat(finalize(demo, r1).getStatusCode()).isEqualTo(HttpStatus.OK);
        pg.update("UPDATE tenants SET is_demo = false WHERE id = ?", demo.tenant());

        T review = tenant(null);
        pg.update("INSERT INTO tenant_courier_simulation (tenant_id) VALUES (?)", review.tenant());
        pieces(review, 150, "available");
        UUID r2 = receipt(review);
        line(review, r2, 5);
        assertThat(finalize(review, r2).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void e4_trial_isMax() {
        T t = tenant(null);
        pg.update("INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_ends_at) "
            + "VALUES (?, 'trialing', 'max', 'month', 1, now() + interval '10 days')", t.tenant());
        JsonNode u = usage(t);
        assertThat(u.path("source").asText()).isEqualTo("trial");
        assertThat(u.path("pieces").path("limit").isNull()).isTrue();
        assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(t), null).getStatusCode())
            .isNotEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── switches ────────────────────────────────────────────────────────────────

    @Test
    void d1_dryRun_nothingRefused_oneWouldBlockLine(CapturedOutput out) {
        settings.setForTest(true, true, false);
        T t = tenant(null);
        pieces(t, 150, "available");
        UUID receipt = receipt(t);
        line(t, receipt, 3);
        assertThat(finalize(t, receipt).getStatusCode()).isEqualTo(HttpStatus.OK);
        String line = "entitlement WOULD BLOCK tenant=" + t.tenant() + " action=receiving_finalize dimension=pieces "
            + "counted=150 adding=3 limit=150";
        assertThat(out.getAll()).contains(line);
        assertThat(out.getAll().split(java.util.regex.Pattern.quote(line), -1)).hasSize(2);   // exactly once
        // Plan features don't follow the limits' dry run (2026-12-10): a Free store's /me says Analytics is off.
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(t), null)).path("planFeatures").path("analytics")
            .asBoolean(true)).isFalse();
    }

    @Test
    void d2_enforcedOff_nothingRefused(CapturedOutput out) {
        settings.setForTest(false, false, false);
        T t = tenant(null);
        pieces(t, 150, "available");
        UUID receipt = receipt(t);
        line(t, receipt, 3);
        assertThat(finalize(t, receipt).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"Second\"}").getStatusCode())
            .isEqualTo(HttpStatus.CREATED);
        // Plan features don't follow the limit switches (2026-12-10): Analytics is still locked on Free.
        assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(t), null).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(out.getAll()).contains("entitlement WOULD BLOCK tenant=" + t.tenant() + " action=receiving_finalize");
        assertThat(out.getAll())
            .doesNotContain("entitlement blocked tenant=" + t.tenant() + " action=receiving_finalize");
    }

    // ── users ───────────────────────────────────────────────────────────────────

    @Test
    void u1_free_oneUser_aNewWorkerIsRefused() {
        T t = tenant(null);
        ResponseEntity<String> res = createWorker(t, "Mona", "1111");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("USER_LIMIT_REACHED");
        assertThat(b.path("details").path("limit").asInt()).isEqualTo(1);
        assertThat(b.path("details").path("counted").asInt()).isEqualTo(1);
        assertThat(pg.queryForObject("SELECT count(*) FROM users WHERE tenant_id = ?", Integer.class, t.tenant()))
            .isEqualTo(1);
    }

    @Test
    void u2_plus_workerCountedOnce_tabletSignInAddsNothing_thirdRefused() {
        T t = tenant("plus");
        ResponseEntity<String> made = createWorker(t, "Mona", "2222");
        assertThat(made.getStatusCode()).as(made.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(usage(t).path("users").path("used").asInt()).isEqualTo(2);
        // A station (tablet) is never a user: the worker's PIN sign-in on it changes nothing.
        String station = jwt.issueAccessToken(t.owner(), t.tenant(), "owner");
        send(HttpMethod.POST, "/api/v1/auth/pin", station, "{\"pin\":\"2222\"}");
        assertThat(usage(t).path("users").path("used").asInt()).isEqualTo(2);
        assertThat(createWorker(t, "Sara", "3333").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // A deactivated user frees the slot.
        pg.update("UPDATE users SET active = false WHERE tenant_id = ? AND name = 'Mona'", t.tenant());
        assertThat(createWorker(t, "Sara", "3333").getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void u3_bazarAddSeller_existingWorkerNeverBlocked_newSellerRefused() {
        T t = tenant("pro");
        for (int i = 0; i < 4; i++) {
            assertThat(createWorker(t, "W" + i, "40" + i + "0").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        ResponseEntity<String> ev = send(HttpMethod.POST, "/api/v1/bazar-events", owner(t),
            "{\"name\":\"Zamalek\",\"startsOn\":\"2026-12-25\",\"endsOn\":\"2026-12-26\",\"locationName\":\"Zamalek booth\","
                + "\"shopifySyncMode\":\"remove\"}");
        assertThat(ev.getStatusCode()).as(ev.getBody()).isEqualTo(HttpStatus.CREATED);
        String eventId = json(ev).path("id").asText();
        UUID existing = pg.queryForObject("SELECT id FROM users WHERE tenant_id = ? AND name = 'W0'", UUID.class, t.tenant());
        ResponseEntity<String> pick = send(HttpMethod.POST, "/api/v1/bazar-events/" + eventId + "/sellers", owner(t),
            "{\"userId\":\"" + existing + "\"}");
        assertThat(pick.getStatusCode().is2xxSuccessful()).as(pick.getBody()).isTrue();
        ResponseEntity<String> fresh = send(HttpMethod.POST, "/api/v1/bazar-events/" + eventId + "/sellers", owner(t),
            "{\"name\":\"New seller\"}");
        assertThat(fresh.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(fresh).path("code").asText()).isEqualTo("USER_LIMIT_REACHED");
    }

    // ── locations ───────────────────────────────────────────────────────────────

    @Test
    void l1_free_secondLocationRefused_mainProvisioningNeverCounted() {
        T t = tenant(null);
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"Showroom\"}");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode b = json(res);
        assertThat(b.path("code").asText()).isEqualTo("LOCATION_LIMIT_REACHED");
        assertThat(b.path("details").path("limit").asInt()).isEqualTo(1);
        // Re-saving the main warehouse's own name isn't an add.
        assertThat(send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"Main Warehouse\"}")
            .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void l2_archive_refusedWhileCountedPiecesRemain_thenAllowed_listsAndCounts() {
        T t = tenant("pro");
        ResponseEntity<String> made = send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"Showroom\"}");
        assertThat(made.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID showroom = UUID.fromString(json(made).path("id").asText());
        String piece = piecesAt(t, 1, "damaged", showroom).get(0);

        ResponseEntity<String> refused = send(HttpMethod.POST, "/api/v1/locations/" + showroom + "/archive", owner(t), null);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(refused).path("code").asText()).isEqualTo("LOCATION_NOT_EMPTY");
        assertThat(json(refused).path("details").path("pieces").asInt()).isEqualTo(1);

        pg.update("UPDATE pieces SET status = 'sold' WHERE id = ?", piece);   // left custody → not counted
        ResponseEntity<String> ok = send(HttpMethod.POST, "/api/v1/locations/" + showroom + "/archive", owner(t), null);
        assertThat(ok.getStatusCode()).as(ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(pg.queryForObject("SELECT archived_by FROM locations WHERE id = ?", UUID.class, showroom))
            .isEqualTo(t.owner());

        JsonNode list = json(send(HttpMethod.GET, "/api/v1/locations", owner(t), null));
        assertThat(list.findValuesAsText("id")).doesNotContain(showroom.toString());
        assertThat(list.get(0).has("archived_at")).isFalse();
        JsonNode all = json(send(HttpMethod.GET, "/api/v1/locations?includeArchived=true", owner(t), null));
        assertThat(all.findValuesAsText("id")).contains(showroom.toString());
        assertThat(usage(t).path("locations").path("used").asInt()).isEqualTo(1);

        // An archived location is no receiving or transfer target.
        ResponseEntity<String> rec = send(HttpMethod.POST, "/api/v1/receiving/sessions", owner(t),
            "{\"locationId\":\"" + showroom + "\"}");
        assertThat(rec.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void l3_archivingFreesTheSlot_mainAndDefaultCannotBeArchived() {
        T t = tenant("plus");   // 1 location
        ResponseEntity<String> main = send(HttpMethod.POST, "/api/v1/locations/" + t.main() + "/archive", owner(t), null);
        assertThat(main.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(main).path("code").asText()).isEqualTo("LOCATION_CANNOT_BE_ARCHIVED");

        UUID extra = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, archived_at) VALUES (?, ?, 'Old shop', now())", extra, t.tenant());
        assertThat(usage(t).path("locations").path("used").asInt()).isEqualTo(1);
        assertThat(send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"New shop\"}").getStatusCode())
            .isEqualTo(HttpStatus.CONFLICT);
        // Re-creating the archived one by name un-archives it — that IS an add.
        assertThat(send(HttpMethod.POST, "/api/v1/locations", owner(t), "{\"name\":\"Old shop\"}").getStatusCode())
            .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void l4_crossTenant_archiveIs404_andNothingChanges() {
        T a = tenant("pro");
        T b = tenant("pro");
        UUID theirs = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Theirs')", theirs, b.tenant());
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/locations/" + theirs + "/archive", owner(a), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(pg.queryForObject("SELECT archived_at FROM locations WHERE id = ?", Object.class, theirs)).isNull();
        // And the usage of one tenant never counts the other's rows.
        pieces(b, 20, "available");
        assertThat(usage(a).path("pieces").path("used").asInt()).isZero();
    }

    @Test
    void l5_worker_cannotArchive() {
        T t = tenant("pro");
        UUID w = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, role, active, pin_code) VALUES (?, ?, 'W', 'worker'::user_role, true, 'x')",
            w, t.tenant());
        UUID loc = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Spare')", loc, t.tenant());
        assertThat(send(HttpMethod.POST, "/api/v1/locations/" + loc + "/archive",
            jwt.issueAccessToken(w, t.tenant(), "worker"), null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── features ────────────────────────────────────────────────────────────────

    @Test
    void a1_analytics_403OnPlus_200OnPro() {
        T plus = tenant("plus");
        ResponseEntity<String> no = send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(plus), null);
        assertThat(no.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(no).path("code").asText()).isEqualTo("PLAN_FEATURE_LOCKED");
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(plus), null));
        assertThat(me.path("planFeatures").path("analytics").asBoolean(true)).isFalse();
        assertThat(me.path("planFeatures").path("bazarPos").asBoolean(true)).isFalse();
        assertThat(me.has("bazar")).isFalse();

        T pro = tenant("pro");
        assertThat(send(HttpMethod.GET, "/api/v1/analytics/revenue/summary", owner(pro), null).getStatusCode())
            .isEqualTo(HttpStatus.OK);
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(pro), null)).has("planFeatures")).isFalse();
    }

    @Test
    void a2_bazar_newEventRefusedOnPlus_403() {
        T plus = tenant("plus");
        ResponseEntity<String> ev = send(HttpMethod.POST, "/api/v1/bazar-events", owner(plus),
            "{\"name\":\"Zamalek\",\"startsOn\":\"2026-12-25\",\"endsOn\":\"2026-12-26\",\"locationName\":\"Zamalek booth\","
                + "\"shopifySyncMode\":\"remove\"}");
        assertThat(ev.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(ev).path("code").asText()).isEqualTo("PLAN_FEATURE_LOCKED");
        assertThat(pg.queryForObject("SELECT count(*) FROM locations WHERE tenant_id = ?", Integer.class, plus.tenant()))
            .isEqualTo(1);
    }

    // ── never blocked while over ────────────────────────────────────────────────

    @Test
    void o1_overTheLimit_stockTakeAndTransfersStillWork_restrictedBanner() {
        T t = tenant(null);
        pieces(t, 200, "available");
        UUID other = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Shop')", other, t.tenant());

        ResponseEntity<String> st = send(HttpMethod.POST, "/api/v1/stock-takes/sessions", owner(t),
            "{\"scopeType\":\"all\",\"locationId\":\"" + t.main() + "\"}");
        assertThat(st.getStatusCode().is2xxSuccessful()).as(st.getBody()).isTrue();
        ResponseEntity<String> tr = send(HttpMethod.POST, "/api/v1/transfers", owner(t),
            "{\"destinationLocationId\":\"" + other + "\",\"transferType\":\"showroom\",\"transferMode\":\"round_trip\"}");
        assertThat(tr.getStatusCode().is2xxSuccessful()).as(tr.getBody()).isTrue();

        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(t), null));
        assertThat(me.path("planLimitNotice").path("kind").asText()).isEqualTo("restricted");
        assertThat(me.path("planLimitNotice").path("dimension").asText()).isIn("pieces", "locations");
    }

    /**
     * Transfers are NEVER limited: a Free store over EVERY limit (pieces 200 / 150, users 4 / 1, locations 3 / 1), with
     * enforcement ON and dry run off, runs every transfer action — round trip (create, scan-out, send, reconcile,
     * scan-back, close), one-way move (create, scan-out, close-one-way) and its bring-back (create, return-scan-out, send,
     * reconcile, scan-back, close). None answers an entitlement 409 / 404. The add guard really is refusing (control).
     */
    @Test
    void t1_overEveryLimit_enforced_everyTransferActionWorks() {
        T t = tenant(null);
        List<String> ps = pieces(t, 200, "available");
        for (int i = 0; i < 3; i++) {
            pg.update("INSERT INTO users (id, tenant_id, name, role, active, pin_code) VALUES (?, ?, ?, 'worker'::user_role, true, 'x')",
                UUID.randomUUID(), t.tenant(), "W" + i);
        }
        UUID shopA = UUID.randomUUID();
        UUID shopB = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Shop A')", shopA, t.tenant());
        pg.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Shop B')", shopB, t.tenant());
        String tok = owner(t);

        // Control: the guard is live and refusing adds for this store.
        ResponseEntity<String> add = send(HttpMethod.POST, "/api/v1/locations", tok, "{\"name\":\"Shop C\"}");
        assertThat(add.getStatusCode().value()).isEqualTo(409);
        assertThat(json(add).path("code").asText()).isEqualTo("LOCATION_LIMIT_REACHED");

        // Round trip main → Shop A and back.
        String rt = json(ok(send(HttpMethod.POST, "/api/v1/transfers", tok,
            "{\"destinationLocationId\":\"" + shopA + "\",\"transferType\":\"showroom\",\"transferMode\":\"round_trip\"}")))
            .path("id").asText();
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + rt + "/scan-out", tok, scan(ps.get(0))));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + rt + "/mark-sent", tok, null));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + rt + "/begin-reconcile", tok, null));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + rt + "/scan-back", tok, scanBack(ps.get(0))));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + rt + "/close", tok, null));

        // One-way move main → Shop B.
        String ow = json(ok(send(HttpMethod.POST, "/api/v1/transfers", tok,
            "{\"destinationLocationId\":\"" + shopB + "\",\"transferType\":\"other\",\"transferMode\":\"relocate_out\"}")))
            .path("id").asText();
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + ow + "/scan-out", tok, scan(ps.get(1))));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + ow + "/close-one-way", tok, null));
        assertThat(pg.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, ps.get(1)))
            .isEqualTo("transferred_out");

        // Bring-back Shop B → main.
        String bb = json(ok(send(HttpMethod.POST, "/api/v1/transfers", tok,
            "{\"destinationLocationId\":\"" + t.main() + "\",\"transferType\":\"other\",\"transferMode\":\"relocate_return\","
                + "\"sourceLocationId\":\"" + shopB + "\"}"))).path("id").asText();
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + bb + "/return-scan-out", tok, scan(ps.get(1))));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + bb + "/mark-sent", tok, null));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + bb + "/begin-reconcile", tok, null));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + bb + "/scan-back", tok, scanBack(ps.get(1))));
        ok(send(HttpMethod.POST, "/api/v1/transfers/" + bb + "/close", tok, null));

        assertThat(pg.queryForList("SELECT status::text FROM pieces WHERE id IN (?, ?)", String.class, ps.get(0), ps.get(1)))
            .containsOnly("available");
        assertThat(pg.queryForObject("SELECT count(*) FROM transfers WHERE tenant_id = ? AND status = 'closed'",
            Integer.class, t.tenant())).isEqualTo(3);
    }

    private ResponseEntity<String> ok(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().is2xxSuccessful()).as(r.getStatusCode() + " " + r.getBody()).isTrue();
        String b = r.getBody() == null ? "" : r.getBody();
        assertThat(b).doesNotContain("LIMIT_REACHED").doesNotContain("PLAN_FEATURE_LOCKED");
        // A scan answers 200 with success=false on refusal — that would be a refusal too.
        if (b.contains("\"success\"")) assertThat(json(r).path("success").asBoolean()).as(b).isTrue();
        return r;
    }

    private static String scan(String pieceId) {
        return "{\"barcode\":\"S6B-" + pieceId + "\"}";
    }

    private static String scanBack(String pieceId) {
        return "{\"barcode\":\"S6B-" + pieceId + "\",\"condition\":\"good\"}";
    }

    // ── notices ─────────────────────────────────────────────────────────────────

    @Test
    void n1_meNotice_ownerOnly_80and100() {
        settings.setForTest(true, false, true);
        T t = tenant("plus");
        pieces(t, 850, "available");
        JsonNode me = json(send(HttpMethod.GET, "/api/v1/me", owner(t), null));
        assertThat(me.path("planLimitNotice").path("kind").asText()).isEqualTo("limit_80");
        assertThat(me.path("planLimitNotice").path("used").asInt()).isEqualTo(850);
        UUID w = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, role, active, pin_code) VALUES (?, ?, 'W', 'worker'::user_role, true, 'x')",
            w, t.tenant());
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", jwt.issueAccessToken(w, t.tenant(), "worker"), null))
            .has("planLimitNotice")).isFalse();
        pieces(t, 150, "available");
        assertThat(json(send(HttpMethod.GET, "/api/v1/me", owner(t), null)).path("planLimitNotice").path("kind").asText())
            .isEqualTo("limit_100");
    }

    @Test
    void n2_sweep_oncePerCrossing_reArmBelow70() {
        settings.setForTest(true, false, true);
        T t = tenant("plus");
        List<String> ps = new ArrayList<>(pieces(t, 800, "available"));
        sweepJob.sweep();
        sweepJob.sweep();
        assertThat(notices(t)).containsExactly("limit_80:pieces:1");
        ps.addAll(pieces(t, 200, "available"));
        sweepJob.sweep();
        assertThat(notices(t)).containsExactly("limit_80:pieces:1", "limit_100:pieces:1");
        // 75 % — not low enough to re-arm.
        pg.update("UPDATE pieces SET status = 'sold' WHERE id = ANY(?)", (Object) ps.subList(0, 250).toArray(new String[0]));
        sweepJob.sweep();
        pg.update("UPDATE pieces SET status = 'available' WHERE id = ANY(?)", (Object) ps.subList(0, 250).toArray(new String[0]));
        sweepJob.sweep();
        assertThat(notices(t)).hasSize(2);
        // 60 % → re-armed; back to 85 % → a new 80 % notice (next epoch).
        pg.update("UPDATE pieces SET status = 'sold' WHERE id = ANY(?)", (Object) ps.subList(0, 400).toArray(new String[0]));
        sweepJob.sweep();
        pg.update("UPDATE pieces SET status = 'available' WHERE id = ANY(?)", (Object) ps.subList(0, 250).toArray(new String[0]));
        sweepJob.sweep();
        assertThat(notices(t)).containsExactly("limit_80:pieces:1", "limit_100:pieces:1", "limit_80:pieces:2");
    }

    @Test
    void n3_noticesOff_nothingQueued_andTheEmailRenders() {
        T t = tenant("plus");
        pieces(t, 900, "available");
        sweepJob.sweep();
        assertThat(notices(t)).isEmpty();
        BillingNoticeEmail.Rendered r = BillingNoticeEmail.render("limit_100",
            M.createObjectNode().put("dimension", "pieces").put("used", 1000).put("limit", 1000).put("plan_code", "plus"),
            true, Instant.parse("2026-12-20T10:00:00Z"), "https://app.example.test/settings?tab=billing");
        assertThat(r.subject()).contains("You've reached your plan limit").contains("وصلت إلى حد باقتك");
        assertThat(r.html()).contains("1000 of 1000").contains("Traced Plus");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    T tenant(String planCode) {
        return tenantWithId(BILLED.get(NEXT.getAndIncrement()), planCode);
    }

    T tenantWithId(UUID tenant, String planCode) {
        pg.update("INSERT INTO tenants (id, name, created_at) VALUES (?, ?, '2026-11-01T10:00:00Z')", tenant,
            "S6b " + tenant.toString().substring(0, 6));
        UUID owner = UUID.randomUUID();
        pg.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) "
            + "VALUES (?, ?, 'owner', ?, 'h', 'owner'::user_role, true)", owner, tenant, "owner-" + owner + "@test.local");
        UUID main = UUID.randomUUID();
        pg.update("INSERT INTO locations (id, tenant_id, name, is_default, is_fulfillment) "
            + "VALUES (?, ?, 'Main Warehouse', true, true)", main, tenant);
        UUID store = UUID.randomUUID();
        pg.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_encrypted, "
            + "access_token_expires_at) VALUES (?, ?, 'shopify', ?, 'connected', 'completed', 'enc', now() + interval '1000 hours')",
            store, tenant, "s6b-" + tenant.toString().substring(0, 8) + ".myshopify.com");
        UUID product = UUID.randomUUID();
        pg.update("INSERT INTO products (id, tenant_id, store_id, external_id, title) VALUES (?, ?, ?, ?, 'Tee')",
            product, tenant, store, "gid://shopify/Product/" + product);
        UUID variant = UUID.randomUUID();
        pg.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'M', ?)",
            variant, tenant, product, "gid://shopify/ProductVariant/" + variant, "SKU-" + variant.toString().substring(0, 8));
        if (planCode != null) {
            pg.update("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, mode,
                    current_period_start, current_period_end, anchor_at)
                VALUES (?, 'active', ?, 'month', 1, 'test', now() - interval '1 day', now() + interval '29 days',
                    now() - interval '1 day')
                """, tenant, planCode);
        }
        return new T(tenant, owner, main, variant);
    }

    List<String> pieces(T t, int n, String status) {
        return piecesAt(t, n, status, t.main());
    }

    List<String> piecesAt(T t, int n, String status, UUID location) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) ids.add(UUID.randomUUID().toString().replace("-", "").substring(0, 26).toUpperCase());
        pg.update("""
            INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id, last_event_at)
            SELECT x, ?, ?, 'S6B-' || x, 'Q' || substr(md5(x), 1, 9), ?::piece_status, ?, now()
              FROM unnest(?::text[]) AS x
            """, t.tenant(), t.variant(), status, location, ids.toArray(new String[0]));
        return ids;
    }

    UUID order(T t) {
        UUID id = UUID.randomUUID();
        UUID store = pg.queryForObject("SELECT id FROM stores WHERE tenant_id = ?", UUID.class, t.tenant());
        pg.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status) "
            + "VALUES (?, ?, ?, ?, '#9001', 'delivered')", id, t.tenant(), store, "gid://shopify/Order/" + id);
        return id;
    }

    UUID receipt(T t) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/receiving/sessions", owner(t),
            "{\"locationId\":\"" + t.main() + "\"}");
        assertThat(res.getStatusCode().is2xxSuccessful()).as(res.getBody()).isTrue();
        return UUID.fromString(json(res).path("sessionId").asText());
    }

    UUID line(T t, UUID receipt, int qty) {
        ResponseEntity<String> res = send(HttpMethod.POST, "/api/v1/receiving/sessions/" + receipt + "/lines", owner(t),
            "{\"variantId\":\"" + t.variant() + "\",\"quantity\":" + qty + "}");
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(res).path("lineId").asText());
    }

    ResponseEntity<String> finalize(T t, UUID receipt) {
        return send(HttpMethod.POST, "/api/v1/receiving/sessions/" + receipt + "/finalize", owner(t), null);
    }

    ResponseEntity<String> createWorker(T t, String name, String pin) {
        return send(HttpMethod.POST, "/api/v1/users", owner(t),
            "{\"name\":\"" + name + "\",\"role\":\"worker\",\"pin\":\"" + pin + "\"}");
    }

    JsonNode usage(T t) {
        ResponseEntity<String> res = send(HttpMethod.GET, "/api/v1/billing", owner(t), null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        return json(res).path("usage");
    }

    List<String> notices(T t) {
        return pg.queryForList("SELECT kind || ':' || notice_key FROM billing_notices WHERE tenant_id = ? "
            + "ORDER BY created_at, kind", String.class, t.tenant());
    }

    String status(UUID receipt) {
        return pg.queryForObject("SELECT status FROM receipts WHERE id = ?", String.class, receipt);
    }

    int pieceCount(T t) {
        return pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'available'", Integer.class,
            t.tenant());
    }

    String owner(T t) {
        return jwt.issueAccessToken(t.owner(), t.tenant(), "owner");
    }

    ResponseEntity<String> send(HttpMethod method, String path, String bearer, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) h.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(body, h), String.class);
    }

    static JsonNode json(ResponseEntity<String> res) {
        try {
            return M.readTree(res.getBody() == null ? "{}" : res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
