package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6a — THE move to Free after a failed payment (approved 2026-12-03). A {@code past_due} subscription (a
 * declined renewal, or a chargeback) of the running Kashier mode moves to the Free plan at
 * {@link BillingDowngrade#downgradeAt} — the first 03:00 Cairo at least 6 h after {@code past_due_since}. NO automatic
 * retry of the card, ever.
 *
 * <p>Never moved (held — tried again by the next run):
 * <ul>
 *   <li>an attempt of the subscription still in flight — {@code pending} / {@code failed_ambiguous} (we don't know yet
 *       whether money moved: a Pay now, a "Use another card" session still open) or {@code needs_review}
 *       (S5 rule: needs_review NEVER causes a downgrade);</li>
 *   <li>billing no longer on for the tenant ({@link BillingRollout#on}).</li>
 * </ul>
 * One transaction per tenant under the tenant's billing advisory lock (the same key as checkout, renewal and Pay now,
 * so a Pay now can't be claimed half-way through): the subscription → Free ({@link BillingSubscriptionWriter#moveToFree},
 * guarded on {@code past_due_since}), the subscription's still-open periods → 'unpaid', ledger
 * {@code downgraded_to_free}, and the owners' "moved to Free" notice. Nothing else of the tenant is touched — no user,
 * location, piece or setting is changed or deleted.
 *
 * <p>Off ({@code TRACED_BILLING_DOWNGRADE_ENABLED=false}) → nothing. Dry run ({@code TRACED_BILLING_DOWNGRADE_DRY_RUN},
 * default true) → every check runs and {@code would downgrade tenant=…} is logged; nothing is written.
 */
@Component
public class BillingDowngradeService {

    private static final Logger log = LoggerFactory.getLogger(BillingDowngradeService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Outcome { DOWNGRADED, DRY_RUN, NOT_YET, HELD, NOTHING }

    public record Result(int candidates, int downgraded, int wouldDowngrade, int held) {}

    /** Attempt statuses that hold the downgrade: money may have moved, or ops must look first. */
    static final String IN_FLIGHT_SQL = """
            SELECT a.status FROM billing_charge_attempts a
              LEFT JOIN billing_periods p ON p.id = a.period_id AND p.tenant_id = a.tenant_id
             WHERE a.tenant_id = ? AND COALESCE(p.subscription_id, a.subscription_id) = ?
               AND a.status IN ('pending', 'failed_ambiguous', 'needs_review')
            """;

    private final KashierProvider provider;
    private final BillingRollout rollout;
    private final BillingRecoverySettings settings;
    private final BillingNotices notices;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** Kashier S7b — the keep step / restore (optional: a hand-built instance has none). */
    private com.traceability.billing.keep.PlanKeepHook keepHook;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanKeepHook(com.traceability.billing.keep.PlanKeepHook keepHook) {
        this.keepHook = keepHook;
    }


    public BillingDowngradeService(KashierProvider provider, BillingRollout rollout, BillingRecoverySettings settings,
                                   BillingNotices notices, @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                   PlatformTransactionManager txm) {
        this.provider = provider;
        this.rollout = rollout;
        this.settings = settings;
        this.notices = notices;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    /** One run (the nightly 03:00 job and the hourly catch-up both call this). */
    public Result runAt(Instant now, String source) {
        if (!provider.available()) return new Result(0, 0, 0, 0);
        if (!settings.downgradeEnabled()) {
            log.info("billing downgrade: TRACED_BILLING_DOWNGRADE_ENABLED is off — nothing moved ({})", source);
            return new Result(0, 0, 0, 0);
        }
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);
        OffsetDateTime latestSince = OffsetDateTime.ofInstant(now.minus(settings.downgradeMinGrace()),
                java.time.ZoneOffset.UTC);
        // Owner pool: ids only, across tenants. Everything else runs as app_user under each tenant.
        List<Map<String, Object>> rows = ownerJdbc.queryForList("""
                SELECT id, tenant_id FROM billing_subscriptions
                 WHERE state = 'past_due' AND mode = ? AND past_due_since <= ?
                 ORDER BY past_due_since, id
                """, mode, latestSince);
        int downgraded = 0, would = 0, held = 0;
        for (Map<String, Object> r : rows) {
            Outcome o;
            try {
                o = downgrade((UUID) r.get("tenant_id"), (UUID) r.get("id"), now, source);
            } catch (RuntimeException e) {
                log.warn("billing downgrade failed tenant={} subscription={} error={}", r.get("tenant_id"), r.get("id"),
                        e.getClass().getSimpleName());
                continue;
            }
            switch (o) {
                case DOWNGRADED -> downgraded++;
                case DRY_RUN -> would++;
                case HELD -> held++;
                default -> { }
            }
        }
        if (!rows.isEmpty()) {
            log.info("billing downgrade run source={} mode={} candidates={} downgraded={} would_downgrade={} held={} "
                    + "dry_run={}", source, mode, rows.size(), downgraded, would, held, settings.downgradeDryRun());
        }
        return new Result(rows.size(), downgraded, would, held);
    }

    Outcome downgrade(UUID tenantId, UUID subscriptionId, Instant now, String source) {
        boolean dryRun = settings.downgradeDryRun();
        Decided d = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            List<Map<String, Object>> subs = jdbc.queryForList("""
                    SELECT state, mode, plan_code, interval, past_due_since FROM billing_subscriptions
                     WHERE id = ? AND tenant_id = ? FOR UPDATE
                    """, subscriptionId, tenantId);
            if (subs.isEmpty() || !"past_due".equals(subs.get(0).get("state"))) {
                return new Decided(Outcome.NOTHING, null, null);
            }
            Map<String, Object> sub = subs.get(0);
            OffsetDateTime since = toOdt(sub.get("past_due_since"));
            Instant at = BillingDowngrade.downgradeAt(since.toInstant(), settings.downgradeMinGrace());
            if (now.isBefore(at)) return new Decided(Outcome.NOT_YET, null, at);
            if (!rollout.on(tenantId)) return hold(tenantId, subscriptionId, since, "billing_off", dryRun, source, at);
            List<String> inFlight = jdbc.queryForList(IN_FLIGHT_SQL, String.class, tenantId, subscriptionId);
            if (inFlight.contains("needs_review")) {
                return hold(tenantId, subscriptionId, since, "needs_review", dryRun, source, at);
            }
            if (!inFlight.isEmpty()) return hold(tenantId, subscriptionId, since, "attempt_in_flight", dryRun, source, at);
            if (dryRun) return new Decided(Outcome.DRY_RUN, null, at);

            boolean moved = new BillingSubscriptionWriter(jdbc).moveToFree(tenantId, subscriptionId, since);
            if (!moved) return new Decided(Outcome.NOTHING, null, at);
            // S7b (Q6): the keep step for Free applies 7 days later (PlanKeepJob).
            if (keepHook != null) keepHook.movedToFree(tenantId, since);
            int unpaid = jdbc.update("UPDATE billing_periods SET status = 'unpaid' "
                    + "WHERE tenant_id = ? AND subscription_id = ? AND status = 'open'", tenantId, subscriptionId);
            ObjectNode det = JSON.createObjectNode();
            det.put("from_plan_code", (String) sub.get("plan_code"));
            det.put("from_interval", (String) sub.get("interval"));
            det.put("mode", (String) sub.get("mode"));
            det.put("past_due_since", since.toInstant().toString());
            det.put("downgrade_at", at.toString());
            det.put("periods_unpaid", unpaid);
            det.put("source", source);
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                    + "VALUES (?, ?, 'downgraded_to_free', 'system', ?::jsonb)", tenantId, subscriptionId, det.toString());
            ObjectNode payload = JSON.createObjectNode();
            payload.put("plan_code", (String) sub.get("plan_code"));
            payload.put("at", now.toString());
            notices.queue(tenantId, "downgraded", subscriptionId + ":" + since.toInstant(), (String) sub.get("mode"),
                    payload);
            return new Decided(Outcome.DOWNGRADED, null, at);
        }));
        if (d == null) return Outcome.NOTHING;
        switch (d.outcome()) {
            case DOWNGRADED -> log.info("billing downgraded to Free tenant={} subscription={} source={}", tenantId,
                    subscriptionId, source);
            case DRY_RUN -> log.info("billing downgrade DRY RUN: would downgrade tenant={} subscription={} to Free "
                    + "(downgrade_at={}) source={}", tenantId, subscriptionId, d.at(), source);
            case HELD -> log.info("billing downgrade held tenant={} subscription={} reason={} source={}", tenantId,
                    subscriptionId, d.reason(), source);
            default -> { }
        }
        return d.outcome();
    }

    private record Decided(Outcome outcome, String reason, Instant at) {}

    /** One ledger row per subscription + past_due_since + reason (no hourly spam); nothing in a dry run. */
    private Decided hold(UUID tenantId, UUID subscriptionId, OffsetDateTime since, String reason, boolean dryRun,
                         String source, Instant at) {
        if (!dryRun) {
            Integer seen = jdbc.queryForObject("""
                    SELECT count(*) FROM billing_events
                     WHERE tenant_id = ? AND subscription_id = ? AND type = 'downgrade_held'
                       AND details->>'reason' = ? AND details->>'past_due_since' = ?
                    """, Integer.class, tenantId, subscriptionId, reason, since.toInstant().toString());
            if (seen == null || seen == 0) {
                ObjectNode det = JSON.createObjectNode();
                det.put("reason", reason);
                det.put("past_due_since", since.toInstant().toString());
                det.put("source", source);
                jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                        + "VALUES (?, ?, 'downgrade_held', 'system', ?::jsonb)", tenantId, subscriptionId, det.toString());
            }
        }
        return new Decided(Outcome.HELD, reason, at);
    }

    private static OffsetDateTime toOdt(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type");
    }
}
