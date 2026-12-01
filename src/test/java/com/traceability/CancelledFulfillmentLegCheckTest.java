package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.bosta.*;
import com.traceability.integrations.shopify.FulfillmentTrackingCapture;
import com.traceability.inventory.WaybillResolver;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.lambdas.JobLambda;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S1 (ClickUp 123ru7v34j5) — the Shopify-cancel hint: a Bosta fulfillment that turns 'cancelled' while its number is a
 * live Bosta forward leg → ONE read-only Bosta lookup (CancelledFulfillmentLegCheckJob). Shopify payloads go through the
 * real capture; JobRunr and Bosta are mocked; the job is run by hand. Bare numeric 10-digit tracking numbers.
 *
 *   c1 cancel → enqueued once (deterministic id) → Bosta 400 → SUSPECTED (count 1, last_polled_at touched, never
 *      confirmed, still 'created') → the waybill is no longer packable
 *   c2 cancel → Bosta still has it (a Shopify-only cancel) → unchanged, the key's positive control stamped
 *   c3 a replayed cancelled payload → still one enqueue (one lookup)
 *   c4 no enqueue: a live fulfillment, a non-Bosta carrier, a replaced leg, an already-suspected leg, a confirmed one
 *   c5 the job makes no call: replaced / already suspected meanwhile, a simulated (review) tenant, a known-bad key
 *   c6 inconclusive (404 / 401 / 5xx / timeout / other) → nothing changes; a rate limit → re-scheduled, nothing changes
 *   c8 401 / 403 → the key's auth failure is recorded (lookup_auth_failed_at — confirmation paused for the tenant, as
 *      ActiveForwardLegCheckJob); never an observation, the leg unchanged
 *   c7 BostaFulfillmentLinkService D2: the OLD delivery answers "Delivery not found" → the old leg is suspected (still
 *      refused 'old_delivery_live'); a found old delivery leaves it unsuspected
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CancelledFulfillmentLegCheckTest {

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
        r.add("bosta.fulfillment-link.max-backoff-ms", () -> "0");
    }

    @Autowired JdbcTemplate                     jdbc;
    @Autowired ObjectMapper                     mapper;
    @Autowired PlatformTransactionManager       txm;
    @Autowired FulfillmentTrackingCapture       capture;
    @Autowired CancelledFulfillmentLegCheckJob  job;
    @Autowired BostaFulfillmentLinkService      fulfillmentLink;
    @Autowired WaybillResolver                  resolver;
    @Autowired EncryptionService                encryption;
    @MockBean  BostaGateway                     gateway;
    @MockBean  BostaV2Client                    bostaV2;
    @MockBean  JobScheduler                     jobScheduler;

    private TransactionTemplate tx;
    private final Map<String, JsonNode> bosta = new ConcurrentHashMap<>();

    @BeforeAll void setup() { tx = new TransactionTemplate(txm); }

    @BeforeEach
    void stub() {
        reset(gateway, bostaV2, jobScheduler);
        bosta.clear();
        when(gateway.fetchDelivery(anyString(), anyString())).thenAnswer(inv -> {
            JsonNode raw = bosta.get((String) inv.getArgument(1));
            if (raw == null) throw new DeliveryNotFoundException("not found");
            return BostaDelivery.fromRaw(inv.getArgument(1), raw);
        });
        when(bostaV2.searchDeliveriesPage(anyString(), anyInt(), anyInt(), anyString())).thenReturn(java.util.List.of());
    }

    @AfterEach void clear() { TenantContext.clear(); }

    final class Shop {
        final PackFixtures f;
        final UUID packer, variant;
        final String key;
        Shop(String name, boolean bostaAccount) {
            f = new PackFixtures(jdbc, name);
            jdbc.update("UPDATE stores SET status = 'connected' WHERE id = ?", f.store);
            jdbc.update("UPDATE tenants SET pick_pack_mode = 'waybill_scan' WHERE id = ?", f.tenant);
            key = "key-" + f.tenant;
            if (bostaAccount) {
                jdbc.update("INSERT INTO courier_accounts (tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                    "VALUES (?, 'bosta', ?, ?, 'active')", f.tenant, encryption.encrypt(key), "wh-" + f.tenant);
            }
            packer = f.user("Mona", "worker");
            variant = f.variant("Dress", "DR-" + name, null);
        }
        /** A Shopify order with a 'created' Bosta forward leg its live fulfillment carries. */
        Leg order(String number, long fid) {
            UUID id = f.orderWith(number, "new", 0, "gid://shopify/Order/" + Math.abs(UUID.randomUUID().getMostSignificantBits()));
            f.item(id, variant, 1);
            String tn = f.forward(id);
            capture(this, id, payload(f(fid, "success", "2026-11-24T21:36:00+02:00", "Bosta", tn)));
            return new Leg(id, tn, jdbc.queryForObject("SELECT id FROM shipments WHERE tracking_number = ?", UUID.class, tn), fid);
        }
        void cancel(Leg l) { capture(this, l.order(), payload(f(l.fid(), "cancelled", "2026-11-24T21:51:46+02:00", "Bosta", l.tn()))); }
    }

    record Leg(UUID order, String tn, UUID shipment, long fid) {}

    // ── c1 / c2 the check ────────────────────────────────────────────────────

    @Test
    void c1_cancel_enqueuedOnce_bosta400_suspected_notPackable() {
        Shop s = new Shop("c1", true);
        Leg l = s.order("#19346", 7350000000001L);
        verify(jobScheduler, after(300).never()).enqueue(any(UUID.class), any(JobLambda.class));   // a live fulfillment
        s.cancel(l);
        verify(jobScheduler, timeout(3000).times(1)).enqueue(
            eq(CancelledFulfillmentLegCheckJob.jobId(s.f.tenant, l.shipment(), String.valueOf(l.fid()))), any(JobLambda.class));

        job.check(s.f.tenant, l.shipment(), 1);                       // Bosta: "Delivery not found" (not in the map)

        verify(gateway, times(1)).fetchDelivery(s.key, l.tn());
        Map<String, Object> row = leg(l.shipment());
        assertThat(row.get("provider_not_found_at")).isNotNull();
        assertThat(row.get("not_found_count")).isEqualTo(1);
        assertThat(row.get("provider_deleted_at")).as("never confirmed here").isNull();
        assertThat(row.get("internal_state")).isEqualTo("created");
        assertThat((Boolean) row.get("polled_now")).as("last_polled_at touched").isTrue();

        TenantContext.set(s.f.tenant);
        assertThat(resolver.resolve(l.tn(), s.packer).detail()).isEqualTo("SUSPECTED_IN_BOSTA");
    }

    @Test
    void c2_cancel_stillInBosta_unchanged_positiveControlStamped() {
        Shop s = new Shop("c2", true);
        Leg l = s.order("#19347", 7350000000002L);
        inBosta(l.tn(), 10);
        s.cancel(l);
        verify(jobScheduler, timeout(3000).times(1)).enqueue(any(UUID.class), any(JobLambda.class));

        job.check(s.f.tenant, l.shipment(), 1);

        verify(gateway, times(1)).fetchDelivery(s.key, l.tn());
        assertUnchanged(l);
        assertThat(jdbc.queryForObject("SELECT lookup_ok_at IS NOT NULL FROM courier_accounts WHERE tenant_id = ?",
            Boolean.class, s.f.tenant)).isTrue();
        TenantContext.set(s.f.tenant);
        assertThat(resolver.resolve(l.tn(), s.packer).code()).as("still packable").isEqualTo(WaybillResolver.Code.OPEN);
    }

    // ── c3 / c4 enqueue rules ────────────────────────────────────────────────

    @Test
    void c3_replayedCancel_oneEnqueue() {
        Shop s = new Shop("c3", true);
        Leg l = s.order("#19348", 7350000000003L);
        s.cancel(l);
        s.cancel(l);                                                  // the same webhook again
        s.cancel(l);
        verify(jobScheduler, after(1000).times(1)).enqueue(any(UUID.class), any(JobLambda.class));
    }

    @Test
    void c4_noEnqueue_nonBosta_replaced_alreadySuspected_confirmed() {
        Shop s = new Shop("c4", true);
        // A non-Bosta carrier carrying a Bosta leg's number.
        Leg wijha = s.order("#19350", 7350000000010L);
        capture(s, wijha.order(), payload(f(7350000000011L, "cancelled", "2026-11-24T21:51:46+02:00", "Wijha", wijha.tn())));
        // A replaced leg.
        Leg replaced = s.order("#19351", 7350000000012L);
        jdbc.update("UPDATE shipments SET superseded_at = now(), superseded_reason = 'shopify_tracking_edit', " +
            "internal_state = 'cancelled' WHERE id = ?", replaced.shipment());
        s.cancel(replaced);
        // Already suspected / confirmed.
        Leg suspected = s.order("#19352", 7350000000013L);
        jdbc.update("UPDATE shipments SET provider_not_found_at = LOCALTIMESTAMP, not_found_count = 1 WHERE id = ?", suspected.shipment());
        s.cancel(suspected);
        Leg confirmed = s.order("#19353", 7350000000014L);
        jdbc.update("UPDATE shipments SET provider_deleted_at = now(), provider_deleted_reason = 'deleted_in_bosta', " +
            "internal_state = 'cancelled' WHERE id = ?", confirmed.shipment());
        s.cancel(confirmed);

        verify(jobScheduler, after(1000).never()).enqueue(any(UUID.class), any(JobLambda.class));
        verifyNoInteractions(gateway);
    }

    // ── c5 / c6 the job's own guards and answers ─────────────────────────────

    @Test
    void c5_jobMakesNoCall_replacedOrSuspectedMeanwhile_simulated_knownBadKey() {
        Shop s = new Shop("c5", true);
        Leg replaced = s.order("#19360", 7350000000020L);
        jdbc.update("UPDATE shipments SET superseded_at = now(), superseded_reason = 'shopify_tracking_edit', " +
            "internal_state = 'cancelled' WHERE id = ?", replaced.shipment());       // V202 CHECK: a replaced leg is cancelled
        job.check(s.f.tenant, replaced.shipment(), 1);
        Leg suspected = s.order("#19361", 7350000000021L);
        jdbc.update("UPDATE shipments SET provider_not_found_at = LOCALTIMESTAMP, not_found_count = 1 WHERE id = ?", suspected.shipment());
        job.check(s.f.tenant, suspected.shipment(), 1);

        Shop bad = new Shop("c5bad", true);
        Leg badLeg = bad.order("#19362", 7350000000022L);
        jdbc.update("UPDATE courier_accounts ca SET key_auth_bad_at = now(), key_auth_fail_key_hash = " +
            "encode(sha256(convert_to(ca.api_key_encrypted, 'UTF8')), 'hex') WHERE tenant_id = ?", bad.f.tenant);
        job.check(bad.f.tenant, badLeg.shipment(), 1);

        Shop sim = new Shop("c5sim", false);                          // a simulated tenant never has a Bosta account
        jdbc.update("INSERT INTO tenant_courier_simulation (tenant_id, note) VALUES (?, 's1 test')", sim.f.tenant);
        Leg simLeg = sim.order("#19363", 7350000000023L);
        job.check(sim.f.tenant, simLeg.shipment(), 1);

        verifyNoInteractions(gateway);
        assertUnchanged(replaced);
        assertUnchanged(badLeg);
        assertUnchanged(simLeg);
    }

    @Test
    void c6_inconclusive_nothingChanges_rateLimitReschedules() {
        Shop s = new Shop("c6", true);
        Leg l = s.order("#19370", 7350000000030L);
        RuntimeException[] answers = {
            new BostaAuthException("Bosta API error (401)", 401, null),
            new BostaTransientException("Bosta 5xx fetching delivery"),
            new BostaTransientException("Network error fetching delivery", new java.net.SocketTimeoutException("read timed out")),
            new BostaException("Bosta API error (422)"),
        };
        for (RuntimeException a : answers) {
            reset(gateway);
            when(gateway.fetchDelivery(anyString(), anyString())).thenThrow(a);
            job.check(s.f.tenant, l.shipment(), 1);
            assertUnchanged(l);
        }
        reset(gateway);
        when(gateway.fetchDelivery(anyString(), anyString())).thenReturn(null);   // 404
        job.check(s.f.tenant, l.shipment(), 1);
        assertUnchanged(l);

        reset(gateway);
        when(gateway.fetchDelivery(anyString(), anyString())).thenThrow(new BostaRateLimitException(30));
        job.check(s.f.tenant, l.shipment(), 1);
        assertUnchanged(l);
        verify(jobScheduler, times(1)).schedule(any(Instant.class), any(JobLambda.class));
        job.check(s.f.tenant, l.shipment(), 10);                     // the last attempt: no further re-schedule
        verify(jobScheduler, times(1)).schedule(any(Instant.class), any(JobLambda.class));
    }

    @Test
    void c8_keyRefused_authFailureRecorded_neverAnObservation() {
        for (int status : new int[]{401, 403}) {
            Shop s = new Shop("c8-" + status, true);
            Leg l = s.order("#1938" + (status % 10), 7350000000080L + status);
            jdbc.update("UPDATE shipments SET last_polled_at = now() - INTERVAL '2 hours' WHERE id = ?", l.shipment());
            assertThat(authFailedAt(s)).isNull();
            reset(gateway);
            when(gateway.fetchDelivery(anyString(), anyString()))
                .thenThrow(new BostaAuthException("Bosta API error (" + status + ")", status, null));

            job.check(s.f.tenant, l.shipment(), 1);

            assertThat(authFailedAt(s)).as(status + ": confirmation paused for the tenant").isNotNull();
            assertUnchanged(l);                                                   // no observation
            Map<String, Object> row = leg(l.shipment());
            assertThat(row.get("internal_state")).isEqualTo("created");
            assertThat(row.get("polled_now")).as("last_polled_at not touched").isEqualTo(false);
            verify(jobScheduler, never()).schedule(any(Instant.class), any(JobLambda.class));
        }
    }

    private Object authFailedAt(Shop s) {
        return jdbc.queryForObject("SELECT lookup_auth_failed_at FROM courier_accounts WHERE tenant_id = ? AND provider = 'bosta'",
            Object.class, s.f.tenant);
    }

    // ── c7 the link service's D2 ─────────────────────────────────────────────

    @Test
    void c7_d2_oldDeliveryNotFound_oldLegSuspected_stillRefused() {
        Shop s = new Shop("c7", true);
        UUID o = s.f.orderWith("#46640", "new", 0, "gid://shopify/Order/" + Math.abs(UUID.randomUUID().getMostSignificantBits()));
        s.f.item(o, s.variant, 1);
        // Linked by discovery / a pack scan: no fulfillment carries the old number (unanchored → D2).
        UUID old = jdbc.queryForObject("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state) " +
            "VALUES (?, ?, 'bosta', '4491317470', 'created') RETURNING id", UUID.class, s.f.tenant, o);
        inBosta("2036246070", 10, "#46640");                          // the new delivery; the old one is gone
        capture(s, o, payload(f(7317931000090L, "success", "2026-10-31T18:49:41+02:00", "Bosta", "2036246070")));

        BostaFulfillmentLinkService.Result r = fulfillmentLink.attempt(s.f.tenant, o, "2036246070", false);

        assertThat(r.verdict()).isEqualTo(BostaFulfillmentLinkService.Verdict.SKIP);
        Map<String, Object> row = leg(old);
        assertThat(row.get("provider_not_found_at")).as("the 400 is an observation").isNotNull();
        assertThat(row.get("not_found_count")).isEqualTo(1);
        assertThat(row.get("provider_deleted_at")).isNull();

        // Positive control, same tenant: the old delivery still in Bosta → never suspected.
        UUID o2 = s.f.orderWith("#46641", "new", 0, "gid://shopify/Order/" + Math.abs(UUID.randomUUID().getMostSignificantBits()));
        s.f.item(o2, s.variant, 1);
        UUID old2 = jdbc.queryForObject("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state) " +
            "VALUES (?, ?, 'bosta', '4491317471', 'created') RETURNING id", UUID.class, s.f.tenant, o2);
        inBosta("4491317471", 10, "#46641");
        inBosta("2036246071", 10, "#46641");
        capture(s, o2, payload(f(7317931000091L, "success", "2026-10-31T18:49:41+02:00", "Bosta", "2036246071")));
        assertThat(fulfillmentLink.attempt(s.f.tenant, o2, "2036246071", false).verdict())
            .isEqualTo(BostaFulfillmentLinkService.Verdict.SKIP);
        assertThat(leg(old2).get("provider_not_found_at")).isNull();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void assertUnchanged(Leg l) {
        Map<String, Object> row = leg(l.shipment());
        assertThat(row.get("provider_not_found_at")).isNull();
        assertThat(row.get("not_found_count")).isEqualTo(0);
        assertThat(row.get("provider_deleted_at")).isNull();
    }

    private Map<String, Object> leg(UUID shipment) {
        return jdbc.queryForMap("SELECT internal_state::text AS internal_state, provider_not_found_at, not_found_count, " +
            "provider_deleted_at, (last_polled_at > now() - INTERVAL '1 minute') AS polled_now FROM shipments WHERE id = ?", shipment);
    }

    private void inBosta(String tn, int state) { inBosta(tn, state, null); }

    private void inBosta(String tn, int state, String reference) {
        ObjectNode raw = mapper.createObjectNode();
        raw.put("_id", "bosta-" + tn);
        raw.put("trackingNumber", tn);
        if (reference != null) raw.put("businessReference", reference);
        raw.put("createdAt", "2026-10-30T10:00:00.000Z");
        raw.put("updatedAt", Instant.now().toString());
        raw.putObject("type").put("code", 10).put("value", "Send");
        raw.putObject("state").put("code", state).put("value", "x");
        bosta.put(tn, raw);
    }

    private void capture(Shop s, UUID o, ObjectNode payload) {
        jdbc.update("UPDATE orders SET raw = ?::jsonb WHERE id = ?", payload.toString(), o);
        String gid = jdbc.queryForObject("SELECT external_id FROM orders WHERE id = ?", String.class, o);
        TenantContext.runAs(s.f.tenant, () -> tx.execute(x -> capture.capture(s.f.store, gid, payload)));
    }

    private ObjectNode f(long id, String status, String updatedAt, String company, String... numbers) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", id);
        n.put("status", status);
        n.put("created_at", "2026-11-24T21:36:00+02:00");
        n.put("updated_at", updatedAt);
        n.put("tracking_company", company);
        if (numbers.length > 0) n.put("tracking_number", numbers[0]);
        ArrayNode arr = n.putArray("tracking_numbers");
        for (String x : numbers) arr.add(x);
        return n;
    }

    private ObjectNode payload(ObjectNode... fulfillments) {
        ObjectNode p = mapper.createObjectNode();
        ArrayNode arr = p.putArray("fulfillments");
        for (ObjectNode n : fulfillments) arr.add(n);
        return p;
    }
}
