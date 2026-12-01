package com.traceability.integrations.bosta;

import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * S1 (ClickUp 123ru7v34j5, approved 2026-12-01) — the Shopify-cancel hint. A merchant who deletes a delivery in
 * Bosta's dashboard usually also cancels the Shopify fulfillment that carries its waybill; the normal deletion check
 * would only notice after the 4-hour safety net (deleted deliveries vanish from Bosta's search, so the status walk
 * never shows them). When {@code FulfillmentTrackingCapture} sees a Bosta fulfillment turn 'cancelled' and its number
 * is a live Bosta forward leg of the order ({@link #CANDIDATE_LEG_SQL}), this job makes ONE read-only by-tracking
 * lookup of that leg (no Bosta write — Mode B unchanged). A Shopify cancel is a HINT only: the merchant may cancel in
 * Shopify while the Bosta delivery stays live (prod: 5 of 111), so only Bosta's own answer counts:
 * <ul>
 *   <li>400 "Delivery not found" → {@link BostaDeletionService#observeNotFound} (the leg is SUSPECTED — never packed,
 *       handed over or printed) and last_polled_at touched, so the suspect queue's normal two-step confirmation
 *       follows ~30 minutes later. Never a confirmation here.</li>
 *   <li>Found → {@link BostaDeletionService#recordKeyOk} only.</li>
 *   <li>401 / 403 → {@link BostaDeletionService#recordKeyAuthFailure} (pauses confirmation for the tenant, exactly as
 *       {@link ActiveForwardLegCheckJob}) — never an observation, nothing on the leg.</li>
 *   <li>404 / 5xx / timeout / rate limit / anything else → nothing on the leg (a rate limit or a busy
 *       bucket re-schedules the check).</li>
 * </ul>
 * Lowest priority, like {@link ActiveForwardLegCheckJob}: the call goes out only when the tenant's Bosta bucket has a
 * token free right now ({@link BostaRateLimiter#hasHeadroom}) at BACKGROUND priority; otherwise — or on a 429 — it is
 * re-scheduled in {@code bosta.cancelled-fulfillment-check.retry-seconds} (60), at most
 * {@code bosta.cancelled-fulfillment-check.max-attempts} (10) times. No transaction is open during the Bosta call.
 * Skipped without a call: a simulated (review) tenant, no active Bosta account, a key Bosta refuses
 * ({@link BostaKeyHealth#knownBadSql}), or a leg that is no longer a candidate when the job runs.
 * Idempotent: enqueued only when a row TURNS cancelled, with a deterministic job id (tenant + shipment + Shopify
 * fulfillment id) — a replayed webhook costs at most one lookup.
 */
@Service
public class CancelledFulfillmentLegCheckJob {

    private static final Logger log = LoggerFactory.getLogger(CancelledFulfillmentLegCheckJob.class);

    /**
     * THE candidate (alias {@code s} = shipments): a live Bosta forward leg still 'created', neither suspected nor
     * confirmed deleted nor replaced. The capture adds the fulfillment side (carrier_class 'bosta', same order, same
     * tracking number); the job re-checks this before its call.
     */
    public static final String CANDIDATE_LEG_SQL =
        "s.provider = 'bosta' AND s.shipment_leg = 'forward' AND s.internal_state = 'created' " +
        "AND s.tracking_number IS NOT NULL AND s.superseded_at IS NULL " +
        "AND NOT " + BostaDeletionService.suspectedOrDeletedSql("s");

    private final JdbcTemplate         jdbc;
    private final TransactionTemplate  tx;
    private final BostaGateway         gateway;
    private final EncryptionService    encryption;
    private final BostaDeletionService deletion;
    private final BostaRateLimiter     limiter;
    private final int                  maxAttempts;
    private final long                 retrySeconds;
    private JobScheduler               jobScheduler;

    public CancelledFulfillmentLegCheckJob(JdbcTemplate jdbc, PlatformTransactionManager txm, BostaGateway gateway,
                                           EncryptionService encryption, BostaDeletionService deletion,
                                           BostaRateLimiter limiter,
                                           @Value("${bosta.cancelled-fulfillment-check.max-attempts:10}") int maxAttempts,
                                           @Value("${bosta.cancelled-fulfillment-check.retry-seconds:60}") long retrySeconds) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.gateway = gateway;
        this.encryption = encryption;
        this.deletion = deletion;
        this.limiter = limiter;
        this.maxAttempts = maxAttempts;
        this.retrySeconds = retrySeconds;
    }

    @Autowired(required = false)
    public void setJobScheduler(JobScheduler jobScheduler) {
        this.jobScheduler = jobScheduler;
    }

    /** The deterministic job id: one check per (tenant, shipment, Shopify fulfillment). */
    public static UUID jobId(UUID tenantId, UUID shipmentId, String fulfillmentId) {
        return UUID.nameUUIDFromBytes(("bosta-cancelled-fulfillment-check:" + tenantId + ":" + shipmentId + ":" + fulfillmentId)
            .getBytes(StandardCharsets.UTF_8));
    }

    /** After the caller's transaction commits (or now, with none): enqueue the check. Never throws. */
    public void enqueueAfterCommit(UUID tenantId, UUID shipmentId, String fulfillmentId) {
        if (jobScheduler == null) return;
        final CancelledFulfillmentLegCheckJob self = this;
        com.traceability.jobs.AfterCommit.runAsync(
            () -> jobScheduler.enqueue(jobId(tenantId, shipmentId, fulfillmentId), () -> self.check(tenantId, shipmentId, 1)),
            failure -> log.warn("Cancelled-fulfillment check: tenant {} shipment {} could not be enqueued: {}",
                tenantId, shipmentId, failure.toString()));
    }

    /** The check (class javadoc). {@code attempt} counts re-schedules for a busy Bosta bucket. */
    @Job(name = "Bosta: check a waybill whose Shopify fulfillment was cancelled", retries = 0)
    public void check(UUID tenantId, UUID shipmentId, int attempt) {
        TenantContext.runAs(tenantId, () -> checkInTenant(tenantId, shipmentId, attempt));
    }

    private void checkInTenant(UUID tenantId, UUID shipmentId, int attempt) {
        List<String> legs = tx.execute(s -> jdbc.queryForList(
            "SELECT s.tracking_number FROM shipments s WHERE s.id = ? AND s.tenant_id = ? AND " + CANDIDATE_LEG_SQL,
            String.class, shipmentId, tenantId));
        if (legs == null || legs.isEmpty()) return;                           // moved, ended, suspected or replaced meanwhile
        String tn = legs.get(0);

        if (Boolean.TRUE.equals(tx.execute(s -> CourierSimulation.isSimulated(jdbc, tenantId)))) return;
        List<Map<String, Object>> keys = tx.execute(s -> jdbc.queryForList(
            "SELECT ca.api_key_encrypted, " + BostaKeyHealth.knownBadSql("ca") + " AS known_bad FROM courier_accounts ca " +
            "WHERE ca.tenant_id = ? AND ca.provider = 'bosta' AND ca.status = 'active'", tenantId));
        if (keys == null || keys.isEmpty() || Boolean.TRUE.equals(keys.get(0).get("known_bad"))) return;
        String apiKey = encryption.decrypt((String) keys.get(0).get("api_key_encrypted"));

        if (limiter != null && !limiter.hasHeadroom(apiKey, 0)) {            // lowest priority: only a free token
            reschedule(tenantId, shipmentId, attempt, "no free Bosta token");
            return;
        }
        try {
            BostaDelivery d = gateway.fetchDelivery(apiKey, tn);              // BACKGROUND, no transaction open
            if (d != null) {
                deletion.recordKeyOk(tenantId);
                log.info("Cancelled-fulfillment check: tenant {} shipment {} — still in Bosta (Shopify-only cancel)",
                    tenantId, shipmentId);
            }                                                                 // null = 404: inconclusive
        } catch (DeliveryNotFoundException e) {
            deletion.observeNotFound(tenantId, shipmentId);
            tx.execute(s -> jdbc.update("UPDATE shipments SET last_polled_at = now() WHERE id = ? AND tenant_id = ?",
                shipmentId, tenantId));
            log.info("Cancelled-fulfillment check: tenant {} shipment {} — not found in Bosta, suspected deleted",
                tenantId, shipmentId);
        } catch (BostaRateLimitException e) {
            reschedule(tenantId, shipmentId, attempt, "rate limited");
        } catch (BostaAuthException e) {                                      // 401 / 403: as ActiveForwardLegCheckJob
            deletion.recordKeyAuthFailure(tenantId);                          // pauses confirmation; never an observation
            log.warn("Cancelled-fulfillment check: tenant {} shipment {} inconclusive: key refused ({})",
                tenantId, shipmentId, e.httpStatus());
        } catch (RuntimeException e) {                                        // 5xx / timeout / other
            log.warn("Cancelled-fulfillment check: tenant {} shipment {} inconclusive: {}", tenantId, shipmentId, e.toString());
        }
    }

    private void reschedule(UUID tenantId, UUID shipmentId, int attempt, String why) {
        if (jobScheduler == null || attempt >= maxAttempts) {
            log.info("Cancelled-fulfillment check: tenant {} shipment {} — {} after {} attempt(s), left to the safety net",
                tenantId, shipmentId, why, attempt);
            return;
        }
        final CancelledFulfillmentLegCheckJob self = this;
        final int next = attempt + 1;
        jobScheduler.schedule(Instant.now().plusSeconds(retrySeconds), () -> self.check(tenantId, shipmentId, next));
    }
}
