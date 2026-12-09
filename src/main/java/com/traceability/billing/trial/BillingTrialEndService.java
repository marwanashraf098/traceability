package com.traceability.billing.trial;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.demo.DemoSeeder;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S8 — THE end of a trial (decisions 4, 5, 10, 12). Every hour (:05 UTC, {@link BillingTrialEndJob}):
 * <ol>
 *   <li>a {@code trialing} subscription whose {@code trial_ends_at} has passed → Free
 *       ({@link BillingSubscriptionWriter#endTrial}, guarded on that end), ledger {@code trial_ended}, the keep step
 *       scheduled 7 days after the end (trigger {@code trial_end}, behind the existing keep switches), and — only while
 *       billing is on for the tenant — the owners' "trial ended — you're on Free now" email. Moved even when billing is
 *       off for the tenant (decision 12: limits stay unlimited there anyway);</li>
 *   <li>a real merchant with NO subscription row whose {@link BillingLaunch#paidStartDeadline} (03:00 Cairo the day after
 *       its paid start date — the whole paid start day is left to subscribe, approved 2026-12-09) has passed → a
 *       {@code free} row ({@link BillingSubscriptionWriter#startFreeAtPaidStart}), ledger
 *       {@code moved_to_free_at_paid_start} and the same keep step (decision 5). No email.</li>
 * </ol>
 * The limits already flip at the end itself (Entitlements: a trial past its end is Free; a row-less tenant past its
 * date is Free) — the job only makes the row say so; a late run changes nothing for the merchant.
 * Never: the demo tenant or a simulated-courier review tenant (checked again under the tenant at move time); an
 * active / past_due subscription (the writer's guards). One transaction per tenant under the tenant's billing advisory
 * lock. Off ({@code TRACED_BILLING_TRIAL_ENABLED=false}) → nothing. Dry run ({@code TRACED_BILLING_TRIAL_END_DRY_RUN},
 * default true) → {@code trial end WOULD MOVE …} is logged, nothing is written.
 */
@Component
public class BillingTrialEndService {

    private static final Logger log = LoggerFactory.getLogger(BillingTrialEndService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Outcome { MOVED, DRY_RUN, NOTHING, EXCLUDED }

    public record Result(int candidates, int moved, int wouldMove) {}

    private final BillingTrialSettings settings;
    private final BillingRollout rollout;
    private final BillingNotices notices;
    private final ObjectProvider<KashierProvider> kashier;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** Kashier S7b keep hook (optional: a hand-built instance has none). */
    private com.traceability.billing.keep.PlanKeepHook keepHook;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanKeepHook(com.traceability.billing.keep.PlanKeepHook keepHook) {
        this.keepHook = keepHook;
    }

    public BillingTrialEndService(BillingTrialSettings settings, BillingRollout rollout, BillingNotices notices,
                                  ObjectProvider<KashierProvider> kashier, @FlywayDataSource DataSource ownerDs,
                                  JdbcTemplate jdbc, PlatformTransactionManager txm) {
        this.settings = settings;
        this.rollout = rollout;
        this.notices = notices;
        this.kashier = kashier;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    /** One run. {@code now} decides what has ended; the writer's guard also checks the database clock. */
    public Result runAt(Instant now, String source) {
        if (!settings.enabled()) return new Result(0, 0, 0);
        int moved = 0, would = 0, candidates = 0;
        // Owner pool: ids only, across tenants. Everything else runs as app_user under each tenant.
        List<Map<String, Object>> trials = ownerJdbc.queryForList("""
                SELECT s.id, s.tenant_id, s.trial_ends_at FROM billing_subscriptions s
                 WHERE s.state = 'trialing' AND s.trial_ends_at <= ?
                 ORDER BY s.trial_ends_at, s.id LIMIT 500
                """, Timestamp.from(now));
        for (Map<String, Object> r : trials) {
            candidates++;
            Outcome o = safely((UUID) r.get("tenant_id"),
                () -> endTrial((UUID) r.get("tenant_id"), (UUID) r.get("id"), now, source));
            if (o == Outcome.MOVED) moved++;
            if (o == Outcome.DRY_RUN) would++;
        }
        List<Map<String, Object>> noRow = ownerJdbc.queryForList("""
                SELECT t.id, t.created_at FROM tenants t
                 WHERE NOT t.is_demo AND t.id <> ?
                   AND NOT EXISTS (SELECT 1 FROM billing_subscriptions s WHERE s.tenant_id = t.id)
                   AND NOT EXISTS (SELECT 1 FROM tenant_courier_simulation c WHERE c.tenant_id = t.id)
                 ORDER BY t.created_at, t.id
                """, DemoSeeder.DEMO_TENANT_ID);
        for (Map<String, Object> r : noRow) {
            Instant end = BillingLaunch.paidStartDeadline(BillingTrials.instant(r.get("created_at")));
            if (now.isBefore(end)) continue;
            candidates++;
            UUID tenantId = (UUID) r.get("id");
            Outcome o = safely(tenantId, () -> freeAtPaidStart(tenantId, now, source));
            if (o == Outcome.MOVED) moved++;
            if (o == Outcome.DRY_RUN) would++;
        }
        if (candidates > 0) {
            log.info("billing trial end run source={} candidates={} moved={} would_move={} dry_run={}", source,
                candidates, moved, would, settings.endDryRun());
        }
        return new Result(candidates, moved, would);
    }

    private Outcome safely(UUID tenantId, java.util.function.Supplier<Outcome> s) {
        try {
            Outcome o = s.get();
            return o == null ? Outcome.NOTHING : o;
        } catch (RuntimeException e) {
            log.warn("billing trial end failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            return Outcome.NOTHING;
        }
    }

    /** A trialing subscription past its end → Free. */
    Outcome endTrial(UUID tenantId, UUID subscriptionId, Instant now, String source) {
        boolean dryRun = settings.endDryRun();
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lock(tenantId);
            List<Map<String, Object>> subs = jdbc.queryForList(
                "SELECT state, trial_ends_at FROM billing_subscriptions WHERE id = ? AND tenant_id = ? FOR UPDATE",
                subscriptionId, tenantId);
            if (subs.isEmpty() || !"trialing".equals(subs.get(0).get("state")) || subs.get(0).get("trial_ends_at") == null) {
                return Outcome.NOTHING;
            }
            Instant end = BillingTrials.instant(subs.get(0).get("trial_ends_at"));
            if (now.isBefore(end)) return Outcome.NOTHING;
            if (!BillingRollout.includedTenant(jdbc, tenantId)) {
                log.info("billing trial end skipped (demo / review tenant) tenant={}", tenantId);
                return Outcome.EXCLUDED;
            }
            if (dryRun) {
                log.info("trial end WOULD MOVE tenant={} subscription={} to Free (trial_ends_at={}) source={}", tenantId,
                    subscriptionId, end, source);
                return Outcome.DRY_RUN;
            }
            if (!new BillingSubscriptionWriter(jdbc).endTrial(tenantId, subscriptionId, end)) return Outcome.NOTHING;
            if (keepHook != null) keepHook.trialEnded(tenantId, end);
            boolean billingOn = rollout.on(tenantId);
            ObjectNode det = JSON.createObjectNode();
            det.put("trial_ends_at", end.toString());
            det.put("paid_start_date", end.atZone(BillingLaunch.CAIRO).toLocalDate().toString());
            det.put("billing_on", billingOn);
            det.put("source", source);
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, 'trial_ended', 'system', ?::jsonb)", tenantId, subscriptionId, det.toString());
            if (billingOn) {
                ObjectNode payload = JSON.createObjectNode();
                payload.put("paid_start_date", end.atZone(BillingLaunch.CAIRO).toLocalDate().toString());
                notices.queue(tenantId, "trial_ended", subscriptionId + ":" + end.getEpochSecond(), mode(), payload);
            }
            log.info("billing trial ended → Free tenant={} subscription={} billing_on={} source={}", tenantId,
                subscriptionId, billingOn, source);
            return Outcome.MOVED;
        }));
    }

    /** A tenant with no subscription row past its paid start date → a Free row (decision 5). */
    Outcome freeAtPaidStart(UUID tenantId, Instant now, String source) {
        boolean dryRun = settings.endDryRun();
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lock(tenantId);
            Integer rows = jdbc.queryForObject("SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ?",
                Integer.class, tenantId);
            if (rows == null || rows > 0) return Outcome.NOTHING;
            if (!BillingRollout.includedTenant(jdbc, tenantId)) return Outcome.EXCLUDED;
            java.time.LocalDate paidStart = BillingLaunch.paidStartDate(jdbc, tenantId);
            Instant end = paidStart == null ? null : BillingLaunch.paidStartDeadline(paidStart);
            if (end == null || now.isBefore(end)) return Outcome.NOTHING;
            if (dryRun) {
                log.info("trial end WOULD MOVE tenant={} (no subscription, paid start {}) to Free source={}", tenantId,
                    paidStart, source);
                return Outcome.DRY_RUN;
            }
            UUID id = new BillingSubscriptionWriter(jdbc).startFreeAtPaidStart(tenantId);
            if (id == null) return Outcome.NOTHING;
            if (keepHook != null) keepHook.trialEnded(tenantId, end);
            ObjectNode det = JSON.createObjectNode();
            det.put("paid_start_date", paidStart.toString());
            det.put("billing_on", rollout.on(tenantId));
            det.put("source", source);
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, 'moved_to_free_at_paid_start', 'system', ?::jsonb)", tenantId, id, det.toString());
            log.info("billing paid start → Free row tenant={} subscription={} source={}", tenantId, id, source);
            return Outcome.MOVED;
        }));
    }

    private void lock(UUID tenantId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
    }

    private String mode() {
        KashierProvider k = kashier.getIfAvailable();
        if (k == null || !k.available()) return "live";
        return k.config().mode().name().toLowerCase(Locale.ROOT);
    }
}
