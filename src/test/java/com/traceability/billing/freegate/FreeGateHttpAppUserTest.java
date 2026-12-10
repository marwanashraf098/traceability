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
 * Free plan gate (2026-12-10) — the WHOLE app as app_user (RLS on, like production), real HTTP.
 *
 *   t1  the gate opens after each move to Free: past-due downgrade, period-end cancel, trial end, the paid-start
 *       03:00 move (a row-less tenant past its deadline) — /me.freeGate setup (owner) / waiting (manager, worker)
 *   t2  never: exempt tenant, within the Free limits, billing off for the tenant, switch off, a paid store
 *   b1  423 FREE_PLAN_SETUP_REQUIRED for every role on a blocked endpoint, before the body is read
 *   b2  allowed: auth / me / billing / free-gate for all; owner-only transfer / bazar / location reads and the
 *       transfer + bazar end actions (a manager / worker still gets 423 there)
 *   b3  webhooks / public endpoints / jobs unaffected (no user principal → never gated)
 *   p1  pick whole variants: tick keeps all, too big refused, no room left refused; untick
 *   p2  scan to keep: every refusal (unknown + other tenant same code, always kept with its order, not in stock,
 *       not in the kept location, already scanned, no room) + undo
 *   p3  scan to put aside: refusals (packed / damaged / lost can't go aside), counter, fits once enough are aside
 *   p4  mixing methods: ticked variant + aside scans inside it + a keep scan
 *   l1  an open transfer at another location blocks confirm (LOCATION_BUSY); resolved → confirm works
 *   c1  confirm: users signed out (sessions revoked), other locations archived, pieces held now, gate clears for
 *       everyone, held pieces can't be reserved / transferred; NO Shopify claim before hide time
 *   c2  refusals: ack missing 400, choice doesn't fit 409, manager / worker 403
 *   s1  Shopify changes only at hide time and only by the held count; the alert's N = held; See which per variant
 *   s2  confirm after hide time → Shopify at once
 *   d1  never confirmed: nothing before default time; at it the default (oldest kept, owner, main) + Shopify, cleared
 *   y1  pay now before hide time: everything restored, Shopify never touched
 *   y2  pay now after hide time: everything restored, +1 for every pushed hold
 *   r1  remind the owner: once an hour per tenant (429), owner 403, one owner_reminder notice; again after an hour
 *   a1  Settings picker on Free re-applies holds now (before hide time: no Shopify; after: claimed at once)
 *   i1  isolation: tenant B's owner on GET /free-gate, /free-gate/held, /billing/keep/pieces sees nothing of A
 *       (even with ?tenantId=A); A's own views are the positive control
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FreeGateHttpAppUserTest {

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

    // ── t: when the gate applies ────────────────────────────────────────────────

    @Test
    void t1_gateOpensAfterEveryMoveToFree() {
        // S6a past-due downgrade
        T pastDue = tenant(null);
        OffsetDateTime since = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0);
        pg.update("UPDATE billing_subscriptions SET state = 'past_due', plan_code = 'plus', mode = 'test', "
            + "current_period_start = now() - interval '31 days', current_period_end = now() - interval '1 day', "
            + "anchor_at = now() - interval '31 days', past_due_since = ? WHERE tenant_id = ?", since, pastDue.tenant());
        assertThat(state(pastDue, pastDue.owner(), "owner")).as("past_due is not Free").isNull();
        writer(pastDue, w -> w.moveToFree(pastDue.tenant(), subId(pastDue), since));
        // period-end cancel
        T cancel = tenant(null);
        OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).withNano(0);
        pg.update("UPDATE billing_subscriptions SET state = 'active', plan_code = 'plus', mode = 'test', "
            + "current_period_start = ?, current_period_end = ?, anchor_at = ?, cancel_at_period_end = true, "
            + "cancel_requested_at = now(), cancel_source = 'owner' WHERE tenant_id = ?", end.minusDays(30), end,
            end.minusDays(30), cancel.tenant());
        writer(cancel, w -> w.endAtPeriodEnd(cancel.tenant(), subId(cancel), end));
        // trial end
        T trial = tenant(null);
        Instant trialEnd = Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        pg.update("UPDATE billing_subscriptions SET state = 'trialing', plan_code = 'max', trial_started_at = now() - "
            + "interval '14 days', trial_ends_at = ?, downgraded_at = NULL WHERE tenant_id = ?",
            java.sql.Timestamp.from(trialEnd), trial.tenant());
        writer(trial, w -> w.endTrial(trial.tenant(), subId(trial), trialEnd));
        // paid-start 03:00 move: a row-less tenant past its deadline (signed up 1 Nov → paid start 10 Dec)
        T paidStart = tenant(null);
        pg.update("DELETE FROM billing_subscriptions WHERE tenant_id = ?", paidStart.tenant());
        now(Instant.parse("2026-12-11T00:59:00Z"));
        assertThat(state(paidStart, paidStart.owner(), "owner")).as("before the deadline").isNull();
        now(Instant.parse("2026-12-11T01:00:00Z"));
        assertThat(state(paidStart, paidStart.owner(), "owner")).isEqualTo("setup");
        now(Instant.now());

        for (T t : List.of(pastDue, cancel, trial)) {
            JsonNode g = me(t, t.owner(), "owner").path(FreeGates.ME_KEY);
            assertThat(g.path("state").asText()).isEqualTo("setup");
            assertThat(g.path("step").asInt()).isEqualTo(1);
            assertThat(g.path("counts").path("users").asLong()).isEqualTo(3);
            assertThat(g.path("recommendedPlan").path("code").asText()).isEqualTo("pro");   // 3 users > Plus's 2
            assertThat(state(t, t.manager(), "manager")).isEqualTo("waiting");
            assertThat(me(t, t.worker(), "worker").path(FreeGates.ME_KEY).path("ownerName").asText()).isEqualTo("Owner");
        }
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_free_gates WHERE tenant_id = ANY(?)", Integer.class,
            (Object) new UUID[] {pastDue.tenant(), cancel.tenant(), trial.tenant(), paidStart.tenant()})).isEqualTo(4);
    }

    @Test
    void t2_neverForExempt_withinLimits_billingOff_switchOff_paid() {
        T exempt = tenantWithId(EXEMPT, null);
        assertThat(state(exempt, exempt.owner(), "owner")).isNull();
        assertThat(send(exempt, exempt.worker(), "worker", HttpMethod.GET, "/api/v1/locations", null)
            .getStatusCode().value()).isEqualTo(200);

        T within = tenant(null);
        pg.update("UPDATE users SET active = false WHERE tenant_id = ? AND role <> 'owner'", within.tenant());
        assertThat(state(within, within.owner(), "owner")).isNull();
        assertThat(send(within, within.owner(), "owner", HttpMethod.GET, "/api/v1/orders", null)
            .getStatusCode().value()).isEqualTo(200);

        T off = tenantWithId(UUID.randomUUID(), null);   // not in TRACED_BILLING_TENANTS
        assertThat(state(off, off.owner(), "owner")).isNull();

        T paid = tenant(null);
        upgradeTo(paid, "plus");
        assertThat(state(paid, paid.owner(), "owner")).isNull();

        T gated = tenant(null);
        assertThat(state(gated, gated.owner(), "owner")).isEqualTo("setup");
        settings.setEnabled(false);
        gates.invalidate(gated.tenant());
        assertThat(state(gated, gated.owner(), "owner")).as("switch off").isNull();
        assertThat(send(gated, gated.worker(), "worker", HttpMethod.GET, "/api/v1/locations", null)
            .getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_free_gates WHERE tenant_id = ANY(?)", Integer.class,
            (Object) new UUID[] {exempt.tenant(), within.tenant(), off.tenant(), paid.tenant()})).isZero();
    }

    // ── b: blocking ─────────────────────────────────────────────────────────────

    @Test
    void b1_blockedForEveryRole() {
        T t = tenant(null);
        for (String[] who : List.of(new String[] {t.owner().toString(), "owner"},
                new String[] {t.manager().toString(), "manager"}, new String[] {t.worker().toString(), "worker"})) {
            for (String path : List.of("/api/v1/orders", "/api/v1/fulfill/queue", "/api/v1/users")) {
                ResponseEntity<String> res = send(t, UUID.fromString(who[0]), who[1], HttpMethod.GET, path, null);
                assertThat(res.getStatusCode().value()).as(who[1] + " " + path).isEqualTo(423);
                assertThat(json(res.getBody()).path("code").asText()).isEqualTo(FreeGateFilter.CODE);
            }
            ResponseEntity<String> post = send(t, UUID.fromString(who[0]), who[1], HttpMethod.POST,
                "/api/v1/receipts", "not json at all");
            assertThat(post.getStatusCode().value()).as("before the body is read").isEqualTo(423);
        }
    }

    @Test
    void b2_allowedPaths() {
        T t = tenant(null);
        UUID other = location(t, "Showroom");
        UUID transfer = openTransfer(t, other);
        for (String[] who : List.of(new String[] {t.owner().toString(), "owner"},
                new String[] {t.manager().toString(), "manager"}, new String[] {t.worker().toString(), "worker"})) {
            UUID u = UUID.fromString(who[0]);
            assertThat(send(t, u, who[1], HttpMethod.GET, "/api/v1/me", null).getStatusCode().value()).isEqualTo(200);
            assertThat(send(t, u, who[1], HttpMethod.GET, "/api/v1/free-gate", null).getStatusCode().value())
                .isEqualTo(200);
            assertThat(send(t, u, who[1], HttpMethod.POST, "/api/v1/auth/logout", "{}").getStatusCode().value())
                .isNotEqualTo(423);
        }
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/billing", null).getStatusCode().value())
            .isEqualTo(200);
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep/pieces", null)
            .getStatusCode().value()).isEqualTo(200);
        // Owner only: transfer / bazar / location reads and the resolving actions.
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/transfers", null).getStatusCode().value())
            .isEqualTo(200);
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/transfers/" + transfer, null)
            .getStatusCode().value()).isEqualTo(200);
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/locations", null).getStatusCode().value())
            .isEqualTo(200);
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/bazar-events", null).getStatusCode().value())
            .isEqualTo(200);
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/transfers/" + transfer + "/cancel", "{}")
            .getStatusCode().value()).isNotEqualTo(423);
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/bazar-events/" + UUID.randomUUID() + "/end",
            "{}").getStatusCode().value()).isNotEqualTo(423);
        // …but not other transfer writes, and not for a manager / worker.
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/transfers", "{}").getStatusCode().value())
            .isEqualTo(423);
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/bazar-events/" + UUID.randomUUID() + "/sell",
            "{}").getStatusCode().value()).isEqualTo(423);
        for (String[] who : List.of(new String[] {t.manager().toString(), "manager"},
                new String[] {t.worker().toString(), "worker"})) {
            UUID u = UUID.fromString(who[0]);
            assertThat(send(t, u, who[1], HttpMethod.GET, "/api/v1/transfers", null).getStatusCode().value())
                .isEqualTo(423);
            assertThat(send(t, u, who[1], HttpMethod.POST, "/api/v1/transfers/" + transfer + "/cancel", "{}")
                .getStatusCode().value()).isEqualTo(423);
        }
    }

    @Test
    void b3_webhooksPublicEndpointsAndJobsUnaffected() {
        T t = tenant(null);
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> kashier = rest.exchange("/api/v1/billing/kashier/webhook", HttpMethod.POST,
            new HttpEntity<>("{}", h), String.class);
        assertThat(kashier.getStatusCode().value()).isNotEqualTo(423);
        ResponseEntity<String> shopifyHook = rest.exchange("/webhooks/shopify/orders/create", HttpMethod.POST,
            new HttpEntity<>("{}", h), String.class);
        assertThat(shopifyHook.getStatusCode().value()).isNotEqualTo(423);
        ResponseEntity<String> portal = rest.exchange("/api/v1/portal/no-such-store/config", HttpMethod.GET,
            new HttpEntity<>(null, h), String.class);
        assertThat(portal.getStatusCode().value()).isNotEqualTo(423);
        // A background path (the jobs' service calls) is never gated: the ledger still moves pieces.
        String piece = pieces(t, t.variant(), 1, "available").get(0);
        inTenant(t, () -> {
            new InventoryLedger(appJdbc).transition(piece, PieceStatus.AVAILABLE, PieceStatus.DAMAGED, "damage", null,
                new TransitionContext(null, null, t.main(), null, "{}"));
            return null;
        });
        assertThat(status(piece)).isEqualTo("damaged");
    }

    // ── p: the three piece methods ─────────────────────────────────────────────

    @Test
    void p1_pickWholeVariants() {
        T t = tenant(null);
        UUID big = variant(t, "Hoodie", "L");
        UUID small = variant(t, "Cap", "One size");
        pieces(t, big, 120, "available");
        pieces(t, small, 25, "available");
        pieces(t, t.variant(), 20, "available");
        pieces(t, t.variant(), 10, "reserved");        // always kept → room 140
        JsonNode v = picker(t);
        assertThat(v.path("room").asLong()).isEqualTo(140);
        assertThat(v.path("alwaysKept").asLong()).isEqualTo(10);
        assertThat(v.path("fits").asBoolean()).isFalse();
        assertThat(tick(t, big, true).getStatusCode().value()).isEqualTo(200);
        assertThat(picker(t).path("kept").asLong()).isEqualTo(120);
        ResponseEntity<String> tooBig = tick(t, small, true);   // 120 + 25 > 140
        assertThat(tooBig.getStatusCode().value()).isEqualTo(409);
        assertThat(json(tooBig.getBody()).path("code").asText()).isEqualTo("VARIANT_TOO_BIG");
        assertThat(variantRow(picker(t), small).path("tooBig").asBoolean()).isTrue();
        assertThat(tick(t, t.variant(), true).getStatusCode().value()).isEqualTo(200);   // 140 / 140
        v = picker(t);
        assertThat(v.path("kept").asLong()).isEqualTo(140);
        assertThat(v.path("roomLeft").asLong()).isZero();
        assertThat(v.path("fits").asBoolean()).isTrue();
        assertThat(v.path("aside").asLong()).isEqualTo(25);
        assertThat(tick(t, small, true).getStatusCode().value()).as("no room left").isEqualTo(409);
        assertThat(tick(t, big, false).getStatusCode().value()).isEqualTo(200);
        assertThat(picker(t).path("kept").asLong()).isEqualTo(20);
    }

    @Test
    void p2_scanToKeep_everyRefusal_andUndo() {
        T t = tenant(null);
        T other = tenant(null);
        List<String> avail = pieces(t, t.variant(), 152, "available");
        String reserved = pieces(t, t.variant(), 1, "reserved").get(0);
        UUID order = order(t);
        allocate(t, orderItem(t, order, t.variant()), reserved);
        String sold = pieces(t, t.variant(), 1, "sold").get(0);
        UUID showroom = location(t, "Showroom");
        String away = pieces(t, t.variant(), 1, "available", showroom).get(0);
        String foreign = pieces(other, other.variant(), 1, "available").get(0);

        assertThat(scan(t, code(avail.get(0)), "keep").path("result").asText()).isEqualTo("ok");
        JsonNode again = scan(t, code(avail.get(0)), "keep");
        assertThat(again.path("code").asText()).isEqualTo("ALREADY_SCANNED");
        assertThat(scan(t, "NOPE-123", "keep").path("code").asText()).isEqualTo("UNKNOWN_PIECE");
        assertThat(scan(t, code(foreign), "keep").path("code").asText()).as("other tenant = unknown")
            .isEqualTo("UNKNOWN_PIECE");
        JsonNode kept = scan(t, code(reserved), "keep");
        assertThat(kept.path("code").asText()).isEqualTo("ALWAYS_KEPT");
        assertThat(kept.path("status").asText()).isEqualTo("reserved");
        assertThat(kept.path("orderNumber").asText()).startsWith("#G");
        assertThat(scan(t, code(sold), "keep").path("code").asText()).isEqualTo("NOT_IN_STOCK");
        assertThat(scan(t, code(away), "keep").path("code").asText()).isEqualTo("NOT_IN_KEPT_LOCATION");
        // room = 150 − 1 reserved = 149: scan 148 more → 149 kept, the 150th refused
        for (int i = 1; i < 149; i++) {
            assertThat(scan(t, code(avail.get(i)), "keep").path("result").asText()).as("scan %s", i).isEqualTo("ok");
        }
        assertThat(scan(t, code(avail.get(149)), "keep").path("code").asText()).isEqualTo("NO_ROOM");
        JsonNode v = picker(t);
        assertThat(v.path("kept").asLong()).isEqualTo(149);
        assertThat(v.path("aside").asLong()).as("unscanned are put aside").isEqualTo(3);
        assertThat(v.path("asideElsewhere").asLong()).as("the showroom piece").isEqualTo(1);
        assertThat(v.path("fits").asBoolean()).isTrue();
        ResponseEntity<String> undo = send(t, t.owner(), "owner", HttpMethod.DELETE,
            "/api/v1/billing/keep/pieces/scans/" + avail.get(0), null);
        assertThat(json(undo.getBody()).path("kept").asLong()).isEqualTo(148);
    }

    @Test
    void p3_scanToPutAside() {
        T t = tenant(null);
        List<String> avail = pieces(t, t.variant(), 153, "available");
        String packed = pieces(t, t.variant(), 1, "packed").get(0);
        String damaged = pieces(t, t.variant(), 1, "damaged").get(0);
        String lost = pieces(t, t.variant(), 1, "lost").get(0);
        // room = 150 − 3 = 147 → 6 must go aside
        assertThat(picker(t).path("stillToPutAside").asLong()).isEqualTo(6);
        for (String p : List.of(packed, damaged, lost)) {
            assertThat(scan(t, code(p), "aside").path("code").asText()).isEqualTo("CANT_PUT_ASIDE");
        }
        for (int i = 0; i < 5; i++) assertThat(scan(t, code(avail.get(i)), "aside").path("result").asText()).isEqualTo("ok");
        assertThat(scan(t, code(avail.get(0)), "aside").path("code").asText()).isEqualTo("ALREADY_SCANNED");
        JsonNode v = picker(t);
        assertThat(v.path("aside").asLong()).isEqualTo(5);
        assertThat(v.path("fits").asBoolean()).isFalse();
        JsonNode last = scan(t, code(avail.get(5)), "aside");
        assertThat(last.path("summary").path("fits").asBoolean()).isTrue();
        assertThat(last.path("summary").path("stillToPutAside").asLong()).isZero();
    }

    @Test
    void p4_mixingMethods() {
        T t = tenant(null);
        UUID b = variant(t, "Hoodie", "L");
        List<String> a = pieces(t, t.variant(), 100, "available");
        List<String> bs = pieces(t, b, 100, "available");
        tick(t, t.variant(), true);                                         // keep all 100 of A
        for (int i = 0; i < 10; i++) scan(t, code(a.get(i)), "aside");      // …but put 10 of them aside
        for (int i = 0; i < 5; i++) scan(t, code(bs.get(i)), "keep");       // and keep 5 of B
        JsonNode v = picker(t);
        assertThat(v.path("kept").asLong()).isEqualTo(95);
        assertThat(v.path("aside").asLong()).isEqualTo(105);
        assertThat(v.path("fits").asBoolean()).isTrue();
        assertThat(variantRow(v, t.variant()).path("kept").asLong()).isEqualTo(90);
        assertThat(variantRow(v, b).path("kept").asLong()).isEqualTo(5);
    }

    // ── l / c: location step and confirm ───────────────────────────────────────

    @Test
    void l1_openTransferBlocksArchiving() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        UUID transfer = openTransfer(t, showroom);
        JsonNode view = json(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null).getBody());
        assertThat(view.path("locationsBlocked").asBoolean()).isTrue();
        JsonNode row = rowById(view.path("locations"), showroom);
        assertThat(row.path("busy").asBoolean()).isTrue();
        assertThat(row.path("transfers").get(0).path("id").asText()).isEqualTo(transfer.toString());
        assertThat(rowById(view.path("locations"), t.main()).path("kept").asBoolean()).isTrue();
        ResponseEntity<String> res = confirm(t, true);
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(json(res.getBody()).path("code").asText()).isEqualTo("LOCATION_BUSY");
        pg.update("UPDATE transfers SET status = 'closed', closed_at = now() WHERE id = ?", transfer);
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT archive_reason FROM locations WHERE id = ?", String.class, showroom))
            .isEqualTo("plan");
    }

    @Test
    void c1_confirm_appliesNow_shopifyNotYet() {
        T t = tenant(null);
        UUID showroom = location(t, "Showroom");
        List<String> main = pieces(t, t.variant(), 155, "available");
        String away = pieces(t, t.variant(), 2, "available", showroom).get(0);
        UUID mgrToken = refreshToken(t, t.manager());
        for (int i = 0; i < 7; i++) scan(t, code(main.get(i)), "aside");
        // 157 counted, room 150: 5 aside at main would do — 7 asked; plus 2 at the showroom (archived) → 9 held
        ResponseEntity<String> res = confirm(t, true);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(json(res.getBody()).path("held").asInt()).isEqualTo(9);
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
            Integer.class, t.tenant())).isEqualTo(9);
        assertThat(status(away)).isEqualTo("plan_held");
        assertThat(pg.queryForList("SELECT id FROM users WHERE tenant_id = ? AND active", UUID.class, t.tenant()))
            .containsExactly(t.owner());
        assertThat(pg.queryForObject("SELECT deactivated_reason FROM users WHERE id = ?", String.class, t.manager()))
            .isEqualTo("plan");
        assertThat(pg.queryForObject("SELECT revoked_at IS NOT NULL FROM refresh_tokens WHERE id = ?", Boolean.class,
            mgrToken)).isTrue();
        assertThat(pg.queryForObject("SELECT archive_reason FROM locations WHERE id = ?", String.class, showroom))
            .isEqualTo("plan");
        // Main warehouse not linked to Shopify → Shopify loses nothing at hide time → no Shopify bar (N = 0).
        assertThat(state(t, t.owner(), "owner")).isNull();
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/orders", null).getStatusCode().value())
            .as("gate cleared").isEqualTo(200);
        // No Shopify before hide time.
        assertThat(pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ?", Integer.class,
            t.tenant())).isZero();
        verify(shopify, never()).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        // Held pieces can't be reserved (picked) or sent on a transfer.
        inTenant(t, () -> {
            InventoryLedger ledger = new InventoryLedger(appJdbc);
            assertThatThrownBy(() -> ledger.transition(main.get(0), PieceStatus.PLAN_HELD, PieceStatus.RESERVED,
                "reserve", null, new TransitionContext(null, null, t.main(), null, "{}")))
                .isInstanceOf(IllegalTransitionException.class);
            assertThatThrownBy(() -> ledger.transition(main.get(0), PieceStatus.PLAN_HELD, PieceStatus.OUT_ON_TRANSFER,
                "relocate_out", null, new TransitionContext(null, null, t.main(), null, "{}")))
                .isInstanceOf(IllegalTransitionException.class);
            return null;
        });
    }

    @Test
    void c2_confirmRefusals() {
        T t = tenant(null);
        pieces(t, t.variant(), 160, "available");
        assertThat(confirm(t, false).getStatusCode().value()).isEqualTo(400);
        ResponseEntity<String> nofit = confirm(t, true);
        assertThat(nofit.getStatusCode().value()).isEqualTo(409);
        assertThat(json(nofit.getBody()).path("code").asText()).isEqualTo("CHOICE_DOES_NOT_FIT");
        assertThat(send(t, t.manager(), "manager", HttpMethod.POST, "/api/v1/free-gate/confirm",
            "{\"acknowledged\":true}").getStatusCode().value()).isEqualTo(403);
        assertThat(send(t, t.worker(), "worker", HttpMethod.POST, "/api/v1/free-gate/confirm",
            "{\"acknowledged\":true}").getStatusCode().value()).isEqualTo(403);
        assertThat(send(t, t.manager(), "manager", HttpMethod.GET, "/api/v1/billing/keep/pieces", null)
            .getStatusCode().value()).isEqualTo(403);
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
    }

    // ── s: Shopify at hide time ─────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void s1_shopifyOnlyAtHideTime_byTheHeldCount_alertN() throws Exception {
        T t = linkedTenant();
        UUID b = variant(t, "Hoodie", "L");
        countedVariant(t, b);
        pieces(t, t.variant(), 150, "available");
        List<String> bs = pieces(t, b, 8, "available");
        for (String p : bs) scan(t, code(p), "aside");
        // A variant Shopify never counted (received after the seed, its receiving +N never applied): held in Traced,
        // not in Shopify's −N.
        UUID c = variant(t, "Cap", "One");
        List<String> caps = pieces(t, c, 2, "available");
        pg.update("UPDATE pieces SET created_at = now() WHERE id = ANY(?)", (Object) caps.toArray(new String[0]));  // after the seed
        for (String p : caps) scan(t, code(p), "aside");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        JsonNode alert = me(t, t.owner(), "owner").path(FreeGates.ME_KEY);
        assertThat(alert.path("state").asText()).isEqualTo("scheduled");
        assertThat(alert.path("heldPieces").asLong()).as("the bar's N = the real Shopify reduction").isEqualTo(8);
        Instant hideAt = Instant.parse(alert.path("hideAt").asText());
        assertThat(me(t, t.owner(), "owner").path(FreeGates.ME_KEY).path("canPay").asBoolean()).isTrue();
        // Managers see the bar (no Pay now); workers don't — but they're signed out by now: check with a fresh one.
        JsonNode held = json(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate/held", null).getBody());
        assertThat(held.path("heldPieces").asLong()).as("held in Traced").isEqualTo(10);
        assertThat(held.path("shopifyDown").asLong()).isEqualTo(8);
        JsonNode row = held.path("variants").get(0);
        assertThat(row.path("variantId").asText()).isEqualTo(b.toString());
        assertThat(row.path("held").asLong()).isEqualTo(8);
        assertThat(row.path("shopifyDown").asLong()).isEqualTo(8);
        assertThat(row.path("shopifyToday").asLong()).isEqualTo(8);
        assertThat(row.path("shopifyAfter").asLong()).isZero();
        JsonNode cap = held.path("variants").get(1);
        assertThat(cap.path("variantId").asText()).isEqualTo(c.toString());
        assertThat(cap.path("held").asLong()).isEqualTo(2);
        assertThat(cap.path("shopifyDown").asLong()).isZero();
        assertThat(cap.path("shopifyAfter").asLong()).isEqualTo(2);

        now(hideAt.minusSeconds(60));
        assertThat(runDue(t)).isNull();
        assertThat(pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ?", Integer.class,
            t.tenant())).isZero();
        now(hideAt);
        assertThat(runDue(t)).isEqualTo("shopify");
        awaitSync(t, "pushed");
        ArgumentCaptor<List<ShopifyGateway.InventoryDelta>> deltas = ArgumentCaptor.forClass(List.class);
        verify(shopify, times(1)).pushPlanHold(any(), any(), deltas.capture(), any(), any(), any());
        assertThat(deltas.getValue()).extracting(ShopifyGateway.InventoryDelta::negativeDelta).containsExactly(-8);
        assertThat(runDue(t)).as("once").isNull();
        verify(shopify, times(1)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertThat(me(t, t.owner(), "owner").path(FreeGates.ME_KEY).isMissingNode()).as("bar ends at hide time").isTrue();
    }

    @Test
    void s2_confirmAfterHideTime_shopifyAtOnce() throws Exception {
        T t = linkedTenant();
        List<String> p = pieces(t, t.variant(), 153, "available");
        for (int i = 0; i < 3; i++) scan(t, code(p.get(i)), "aside");
        now(Instant.now().plus(Duration.ofDays(8)));
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        awaitSync(t, "pushed");
        verify(shopify, times(1)).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertThat(me(t, t.owner(), "owner").path(FreeGates.ME_KEY).isMissingNode()).isTrue();
    }

    // ── i: tenant isolation of the three GETs (RlsCoverageTest COVERED) ─────────

    @Test
    void i1_threeGets_otherTenantSeesNothingOfA() throws Exception {
        T a = linkedTenant();
        List<String> ap = pieces(a, a.variant(), 153, "available");
        T b = tenant(null);
        List<String> aIds = List.of(a.tenant().toString(), a.owner().toString(), a.manager().toString(),
            a.worker().toString(), a.main().toString(), a.variant().toString());
        String leak = "?tenantId=" + a.tenant();   // a client-sent tenant the server must ignore

        // Positive control: A's own owner sees A's users, locations and pieces.
        String aGate = send(a, a.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate", null).getBody();
        assertThat(json(aGate).path("state").asText()).isEqualTo("setup");
        assertThat(aGate).contains(a.owner().toString(), a.main().toString());
        assertThat(send(a, a.owner(), "owner", HttpMethod.GET, "/api/v1/billing/keep/pieces", null).getBody())
            .contains(a.variant().toString());
        for (int i = 0; i < 3; i++) scan(a, code(ap.get(i)), "aside");
        assertThat(confirm(a, true).getStatusCode().value()).isEqualTo(200);
        JsonNode aHeld = json(send(a, a.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate/held", null).getBody());
        assertThat(aHeld.path("heldPieces").asLong()).isEqualTo(3);
        assertThat(aHeld.toString()).contains(a.variant().toString());

        // Tenant B's owner (B is gated too, so it gets the full views) sees none of A — even naming A's tenant.
        for (String path : List.of("/api/v1/free-gate", "/api/v1/billing/keep/pieces", "/api/v1/free-gate/held")) {
            ResponseEntity<String> r = send(b, b.owner(), "owner", HttpMethod.GET, path + leak, null);
            assertThat(r.getStatusCode().value()).as(path).isEqualTo(200);
            assertThat(r.getBody()).as(path).doesNotContain(aIds.toArray(new String[0]));
        }
        JsonNode bHeld = json(send(b, b.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate/held" + leak, null).getBody());
        assertThat(bHeld.path("heldPieces").asLong()).isZero();
        assertThat(bHeld.path("variants").size()).isZero();
        assertThat(json(send(b, b.owner(), "owner", HttpMethod.GET, "/api/v1/free-gate" + leak, null).getBody())
            .path("state").asText()).isEqualTo("setup");
    }

    // ── e: the embedded Shopify app ─────────────────────────────────────────────

    @Test
    void e1_embeddedApp_dataReadsBlocked_landingAllowed() throws Exception {
        T gated = tenant(null);
        assertThat(state(gated, gated.owner(), "owner")).isEqualTo("setup");
        for (String path : List.of("/api/v1/embedded/inventory/summary", "/api/v1/embedded/orders/list",
                "/api/v1/embedded/orders/daily-counts?days=14", "/api/v1/embedded/orders/funnel",
                "/api/v1/embedded/overview/late-to-pack", "/api/v1/embedded/exceptions?limit=10")) {
            ResponseEntity<String> r = embedded(gated, path);
            assertThat(r.getStatusCode().value()).as(path).isEqualTo(423);
            assertThat(json(r.getBody()).path("error").asText()).isEqualTo(FreeGateFilter.CODE);
        }
        for (String path : List.of("/api/v1/embedded/setup", "/api/v1/embedded/stores/status")) {
            assertThat(embedded(gated, path).getStatusCode().value()).as(path).isEqualTo(200);
        }
        T paid = tenant(null);
        upgradeTo(paid, "plus");
        assertThat(embedded(paid, "/api/v1/embedded/inventory/summary").getStatusCode().value()).isEqualTo(200);
    }

    ResponseEntity<String> embedded(T t, String path) throws Exception {
        String shop = pg.queryForObject("SELECT shop_domain FROM stores WHERE id = ?", String.class, t.store());
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(sessionToken(shop));
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    /** A Shopify App Bridge session token for the shop (ShopifySessionTokenFilterTest.makeToken's shape). */
    String sessionToken(String shop) throws Exception {
        java.util.Date now = new java.util.Date();
        com.nimbusds.jwt.JWTClaimsSet claims = new com.nimbusds.jwt.JWTClaimsSet.Builder()
            .issuer("https://" + shop + "/admin").claim("dest", "https://" + shop)
            .subject("gid://shopify/Staff/12345").issueTime(now).notBeforeTime(now)
            .expirationTime(new java.util.Date(now.getTime() + 300_000L)).audience(shopifyClientId).build();
        com.nimbusds.jwt.SignedJWT jwt = new com.nimbusds.jwt.SignedJWT(
            new com.nimbusds.jose.JWSHeader(com.nimbusds.jose.JWSAlgorithm.HS256), claims);
        jwt.sign(new com.nimbusds.jose.crypto.MACSigner(
            shopifyClientSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    // ── k: other moves to Free wait for the gate (PlanKeep.settle) ──────────────

    @Test
    void k1_otherMoveToFree_whileGateOpen_leftToTheGate() {
        T t = tenant(null);
        pieces(t, t.variant(), 154, "available");
        assertThat(inTenant(t, () -> gates.current(t.tenant())).open()).isTrue();
        keep.setSwitches(true, false);   // the keep step live — so only the gate guard can keep it from holding
        try {
            for (String trigger : List.of(PlanKeep.TRIGGER_CANCEL, PlanKeep.TRIGGER_SCHEDULED_CHANGE,
                    PlanKeep.TRIGGER_PAST_DUE_FREE, PlanKeep.TRIGGER_TRIAL_END)) {
                PlanKeep.Outcome o = inTenant(t, () -> keep.settle(t.tenant(), trigger, trigger + ":k1", null));
                assertThat(o.status()).as(trigger).isEqualTo("nothing");
            }
            assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
                Integer.class, t.tenant())).isZero();
            assertThat(pg.queryForObject("SELECT count(*) FROM users WHERE tenant_id = ? AND active", Integer.class,
                t.tenant())).isEqualTo(3);
            assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
            // Control: with the gate switched off the same move DOES hold — the guard above is what stopped it.
            settings.setEnabled(false);
            gates.invalidate(t.tenant());
            PlanKeep.Outcome off = inTenant(t, () -> keep.settle(t.tenant(), PlanKeep.TRIGGER_CANCEL, "cancel:k1-off", null));
            assertThat(off.heldPieces()).isEqualTo(4);
        } finally {
            settings.setEnabled(true);
            keep.setSwitches(false, true);
            gates.invalidate(t.tenant());
        }
    }

    // ── d: never confirmed ──────────────────────────────────────────────────────

    @Test
    void d1_neverConfirmed_defaultAtDefaultTime() throws Exception {
        T t = linkedTenant();
        UUID showroom = location(t, "Showroom");
        List<String> p = pieces(t, t.variant(), 154, "available");
        String away = pieces(t, t.variant(), 1, "available", showroom).get(0);
        FreeGates.Gate g = inTenant(t, () -> gates.current(t.tenant()));
        assertThat(g.open()).isTrue();
        now(g.defaultAt().minusSeconds(1));
        assertThat(runDue(t)).isNull();
        assertThat(state(t, t.owner(), "owner")).isEqualTo("setup");
        now(g.defaultAt());
        assertThat(runDue(t)).isEqualTo("default");
        // 155 counted → oldest 150 at main kept; the 4 newest at main + the showroom one held
        List<String> held = pg.queryForList("SELECT id FROM pieces WHERE tenant_id = ? AND status = 'plan_held' "
            + "ORDER BY id", String.class, t.tenant());
        List<String> expect = new ArrayList<>(p.subList(150, 154));
        expect.add(away);
        assertThat(held).containsExactlyInAnyOrderElementsOf(expect);
        assertThat(pg.queryForList("SELECT id FROM users WHERE tenant_id = ? AND active", UUID.class, t.tenant()))
            .containsExactly(t.owner());
        assertThat(pg.queryForObject("SELECT archive_reason FROM locations WHERE id = ?", String.class, showroom))
            .isEqualTo("plan");
        assertThat(pg.queryForObject("SELECT state FROM billing_free_gates WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("defaulted");
        awaitSync(t, "pushed");
        assertThat(send(t, t.owner(), "owner", HttpMethod.GET, "/api/v1/orders", null).getStatusCode().value())
            .isEqualTo(200);
    }

    // ── y: pay now ──────────────────────────────────────────────────────────────

    @Test
    void y1_payBeforeHideTime_restoresEverything_shopifyUntouched() {
        T t = linkedTenant();
        UUID showroom = location(t, "Showroom");
        List<String> p = pieces(t, t.variant(), 154, "available");
        for (int i = 0; i < 4; i++) scan(t, code(p.get(i)), "aside");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        pay(t, "max");
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
            Integer.class, t.tenant())).isZero();
        assertThat(pg.queryForObject("SELECT count(*) FROM users WHERE tenant_id = ? AND active", Integer.class,
            t.tenant())).isEqualTo(3);
        assertThat(pg.queryForObject("SELECT archived_at IS NULL FROM locations WHERE id = ?", Boolean.class, showroom))
            .isTrue();
        assertThat(state(t, t.owner(), "owner")).isNull();
        assertThat(pg.queryForObject("SELECT state FROM billing_free_gates WHERE tenant_id = ?", String.class,
            t.tenant())).isEqualTo("cleared");
        verify(shopify, never()).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        assertThat(releaseClaims(t)).isZero();
        now(Instant.now().plus(Duration.ofDays(9)));
        assertThat(runDue(t)).as("hide time cancelled").isNull();
    }

    @Test
    void y2_payAfterHideTime_raisedBack() throws Exception {
        T t = linkedTenant();
        List<String> p = pieces(t, t.variant(), 153, "available");
        for (int i = 0; i < 3; i++) scan(t, code(p.get(i)), "aside");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        now(Instant.now().plus(Duration.ofDays(8)));
        assertThat(runDue(t)).isEqualTo("shopify");
        awaitSync(t, "pushed");
        pay(t, "plus");
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (releaseClaims(t) < 3 && System.nanoTime() < deadline) Thread.sleep(50);
        assertThat(releaseClaims(t)).isEqualTo(3);
        assertThat(pg.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
            Integer.class, t.tenant())).isZero();
    }

    // ── r: remind the owner ─────────────────────────────────────────────────────

    @Test
    void r1_remindOwner_onceAnHour() {
        T t = tenant(null);
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/free-gate/remind", "{}")
            .getStatusCode().value()).isEqualTo(403);
        assertThat(send(t, t.manager(), "manager", HttpMethod.POST, "/api/v1/free-gate/remind", "{}")
            .getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> again = send(t, t.worker(), "worker", HttpMethod.POST, "/api/v1/free-gate/remind", "{}");
        assertThat(again.getStatusCode().value()).isEqualTo(429);
        assertThat(json(again.getBody()).path("code").asText()).isEqualTo("REMIND_RATE_LIMITED");
        assertThat(pg.queryForList("SELECT kind FROM billing_notices WHERE tenant_id = ?", String.class, t.tenant()))
            .containsExactly("owner_reminder");
        assertThat(me(t, t.worker(), "worker").path(FreeGates.ME_KEY).path("remindedAt").isTextual()).isTrue();
        now(Instant.now().plus(Duration.ofMinutes(61)));
        assertThat(send(t, t.worker(), "worker", HttpMethod.POST, "/api/v1/free-gate/remind", "{}")
            .getStatusCode().value()).isEqualTo(200);
        assertThat(pg.queryForObject("SELECT count(*) FROM billing_notices WHERE tenant_id = ?", Integer.class,
            t.tenant())).isEqualTo(2);
    }

    // ── a: Settings picker re-applies on Free ───────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void a1_settingsPickerReappliesHolds() throws Exception {
        T t = linkedTenant();
        List<String> p = pieces(t, t.variant(), 153, "available");
        for (int i = 0; i < 3; i++) scan(t, code(p.get(i)), "aside");
        assertThat(confirm(t, true).getStatusCode().value()).isEqualTo(200);
        // Change the choice: keep p0 again, put p3 aside instead.
        send(t, t.owner(), "owner", HttpMethod.DELETE, "/api/v1/billing/keep/pieces/scans/" + p.get(0), null);
        scan(t, code(p.get(3)), "aside");
        ResponseEntity<String> re = send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/free-gate/reapply", "{}");
        assertThat(re.getStatusCode().value()).as(re.getBody()).isEqualTo(200);
        assertThat(status(p.get(0))).isEqualTo("available");
        assertThat(status(p.get(3))).isEqualTo("plan_held");
        assertThat(me(t, t.owner(), "owner").path(FreeGates.ME_KEY).path("heldPieces").asLong()).isEqualTo(3);
        verify(shopify, never()).pushPlanHold(any(), any(), anyList(), any(), any(), any());
        // After hide time a re-apply claims at once.
        now(Instant.now().plus(Duration.ofDays(8)));
        assertThat(runDue(t)).isEqualTo("shopify");
        awaitSync(t, "pushed");
        scan(t, code(p.get(4)), "aside");
        assertThat(send(t, t.owner(), "owner", HttpMethod.POST, "/api/v1/free-gate/reapply", "{}")
            .getStatusCode().value()).isEqualTo(200);
        assertThat(status(p.get(4))).isEqualTo("plan_held");
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (pg.queryForObject("SELECT count(*) FROM plan_hold_shopify_syncs WHERE tenant_id = ? AND status = 'pushed'",
                Integer.class, t.tenant()) < 3 && System.nanoTime() < deadline) Thread.sleep(50);
        // One claim per keep run: confirm (p1, p2) + the first re-apply (p3) at hide time, then the second (p4).
        ArgumentCaptor<List<ShopifyGateway.InventoryDelta>> deltas = ArgumentCaptor.forClass(List.class);
        verify(shopify, times(3)).pushPlanHold(any(), any(), deltas.capture(), any(), any(), any());
        assertThat(deltas.getAllValues().stream().flatMap(List::stream)
            .mapToInt(ShopifyGateway.InventoryDelta::negativeDelta).sum()).as("p0 was released before hide time")
            .isEqualTo(-4);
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
