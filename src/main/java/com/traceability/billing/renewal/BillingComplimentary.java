package com.traceability.billing.renewal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingActor;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.onbehalf.OnBehalfRefused;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A5b — "Next month free" (approved 2026-12-12, C / C2). MONTHLY plans only: the period that starts at the
 * current period's end becomes an EGP 0 {@code billing_periods} row with status {@code 'complimentary'}, on the
 * subscription's own plan, ending at the next anchor boundary ({@link BillingPeriods#nextBoundary} — the renewal day of
 * the month never moves). The renewal job treats it as paid ({@code BillingRenewalService} moves the subscription onto
 * it with {@code advanceRenewal}, nothing charged); the row occupies {@code (tenant, period_start)}, so no charge can be
 * claimed for that month. No receipt (receipts are payment records). Ledger {@code complimentary_period_granted};
 * merchant notice {@code complimentary_period}.
 *
 * <p>Refused: not active, past due, trial, billing off, another Kashier mode, yearly, a cancel or scheduled change
 * pending, the period already ended, any payment in flight, a row already there for the next period, or the current
 * period itself complimentary (one at a time).
 */
@Component
public class BillingComplimentary {

    private static final Logger log = LoggerFactory.getLogger(BillingComplimentary.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BillingRollout rollout;
    private final BillingNotices notices;

    public BillingComplimentary(JdbcTemplate jdbc, PlatformTransactionManager txm, BillingRollout rollout,
                                BillingNotices notices) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.rollout = rollout;
        this.notices = notices;
    }

    /**
     * "Cancel wins" (approved 2026-12-12): a subscription that ends at its period end because of a cancel never starts
     * a pending free month. The renewal already skips a cancelled subscription (so the period is never activated); this
     * marks the not-yet-started complimentary period(s) {@code 'void'} — in the SAME transaction as the cancel's end
     * ({@code BillingScheduledChangeJob}), never earlier, so an "Undo cancel" before the period end keeps the free
     * month. One {@code complimentary_period_voided} ledger row per period (actor system, reason cancel_at_period_end).
     * No charge, no receipt. Caller's connection, transaction and tenant context. Returns how many were voided.
     */
    public static int voidPendingOnCancelEnd(JdbcTemplate jdbc, UUID tenantId, UUID subscriptionId,
                                             OffsetDateTime periodEnd) {
        List<Map<String, Object>> voided = jdbc.queryForList("""
                UPDATE billing_periods SET status = 'void'
                 WHERE tenant_id = ? AND subscription_id = ? AND status = 'complimentary' AND period_start >= ?
                RETURNING id, period_start, period_end, plan_code, interval""", tenantId, subscriptionId, periodEnd);
        for (Map<String, Object> v : voided) {
            ObjectNode d = JSON.createObjectNode();
            d.put("reason", "cancel_at_period_end");
            d.put("period_id", v.get("id").toString());
            d.put("period_start", instantOf(v.get("period_start")));
            d.put("period_end", instantOf(v.get("period_end")));
            d.put("plan_code", (String) v.get("plan_code"));
            d.put("interval", (String) v.get("interval"));
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                    + "VALUES (?, ?, 'complimentary_period_voided', 'system', ?::jsonb)", tenantId, subscriptionId,
                    d.toString());
            log.info("billing complimentary period voided (cancel wins) tenant={} subscription={} period={}", tenantId,
                    subscriptionId, v.get("id"));
        }
        return voided.size();
    }

    private static String instantOf(Object o) {
        if (o instanceof java.sql.Timestamp t) return t.toInstant().toString();
        if (o instanceof OffsetDateTime t) return t.toInstant().toString();
        return String.valueOf(o);
    }

    /** The complimentary period that would be (or was) granted. */
    public record Grant(UUID subscriptionId, String planCode, String interval, int planVersion, OffsetDateTime periodStart,
                        OffsetDateTime periodEnd) {}

    /** Dry run (caller's transaction + tenant context). {@code mode}: the running Kashier mode. */
    public Grant plan(UUID tenantId, String mode) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, state, mode, plan_code, interval, plan_version, current_period_start, current_period_end,
                       anchor_at, cancel_at_period_end, scheduled_plan_code
                  FROM billing_subscriptions WHERE tenant_id = ?""", tenantId);
        if (rows.isEmpty()) throw new OnBehalfRefused("NO_SUBSCRIPTION", "This merchant has no paid plan.");
        Map<String, Object> s = rows.get(0);
        String state = (String) s.get("state");
        if ("trialing".equals(state)) {
            throw new OnBehalfRefused("TRIALING", "This merchant is on a trial — use Extend trial instead.");
        }
        if ("past_due".equals(state)) {
            throw new OnBehalfRefused("PAST_DUE", "The last payment failed — a free month can't cover a declined one.");
        }
        if (!"active".equals(state)) throw new OnBehalfRefused("NOT_ACTIVE", "This merchant has no active paid plan.");
        if (!rollout.on(tenantId)) throw new OnBehalfRefused("BILLING_OFF", "Billing isn't on for this merchant.");
        if (!mode.equals(s.get("mode"))) {
            throw new OnBehalfRefused("MODE_MISMATCH", "This subscription is in another Kashier mode than the server.");
        }
        if (!"month".equals(s.get("interval"))) {
            throw new OnBehalfRefused("YEARLY_NOT_SUPPORTED", "Complimentary periods are for monthly plans only — a "
                    + "yearly plan's renewal day can't move by one month.");
        }
        if (Boolean.TRUE.equals(s.get("cancel_at_period_end"))) {
            throw new OnBehalfRefused("CANCEL_PENDING", "A cancel is scheduled — undo it first.");
        }
        if (s.get("scheduled_plan_code") != null) {
            throw new OnBehalfRefused("SCHEDULED_CHANGE_PENDING", "A plan change is scheduled — the free month would "
                    + "fall on the new plan. Undo the change first.");
        }
        OffsetDateTime start = odt(s.get("current_period_end"));
        OffsetDateTime curStart = odt(s.get("current_period_start"));
        OffsetDateTime anchor = s.get("anchor_at") != null ? odt(s.get("anchor_at")) : curStart;
        if (start == null || anchor == null) throw new OnBehalfRefused("NO_PERIOD", "This subscription has no period.");
        if (!start.isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            throw new OnBehalfRefused("RENEWAL_DUE", "The current period has already ended — its renewal is being "
                    + "processed.");
        }
        Integer inFlight = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE tenant_id = ? AND status IN ('pending', 'failed_ambiguous', 'needs_review')""",
                Integer.class, tenantId);
        if (inFlight != null && inFlight > 0) {
            throw new OnBehalfRefused("PAYMENT_IN_PROGRESS", "A payment is being processed for this merchant.");
        }
        List<String> next = jdbc.queryForList("SELECT status FROM billing_periods WHERE tenant_id = ? AND period_start = ?",
                String.class, tenantId, start);
        if (!next.isEmpty()) {
            throw "complimentary".equals(next.get(0))
                    ? new OnBehalfRefused("ALREADY_COMPLIMENTARY", "The next month is already complimentary.")
                    : new OnBehalfRefused("RENEWAL_IN_PROGRESS", "The next period's renewal has already started.");
        }
        if (curStart != null) {
            List<String> cur = jdbc.queryForList("SELECT status FROM billing_periods WHERE tenant_id = ? "
                    + "AND period_start = ?", String.class, tenantId, curStart);
            if (!cur.isEmpty() && "complimentary".equals(cur.get(0))) {
                throw new OnBehalfRefused("ALREADY_COMPLIMENTARY", "The current month is complimentary — one at a time.");
            }
        }
        OffsetDateTime end = BillingPeriods.nextBoundary(anchor, "month", start);
        return new Grant((UUID) s.get("id"), (String) s.get("plan_code"), "month",
                ((Number) s.get("plan_version")).intValue(), start, end);
    }

    /** Grants it (own transaction, tenant lock). Refusals → {@link OnBehalfRefused}, nothing written. */
    public Grant grant(UUID tenantId, BillingActor actor, String mode) {
        if (actor == null) throw new IllegalArgumentException("actor");
        return TenantContext.runAs(tenantId, () -> tx.execute(st -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            if (actor.alreadyApplied(jdbc, tenantId)) {
                throw new OnBehalfRefused("ALREADY_APPLIED", "This action was already applied.");
            }
            Grant g = plan(tenantId, mode);
            UUID periodId = jdbc.queryForObject("""
                    INSERT INTO billing_periods
                        (tenant_id, subscription_id, period_start, period_end, plan_code, interval, plan_version,
                         amount_minor, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0, 'complimentary') RETURNING id
                    """, UUID.class, tenantId, g.subscriptionId(), g.periodStart(), g.periodEnd(), g.planCode(),
                    g.interval(), g.planVersion());
            ObjectNode d = JSON.createObjectNode();
            d.put("period_id", periodId.toString());
            d.put("period_start", g.periodStart().toInstant().toString());
            d.put("period_end", g.periodEnd().toInstant().toString());
            d.put("plan_code", g.planCode());
            d.put("interval", g.interval());
            d.put("plan_version", g.planVersion());
            actor.ledger(jdbc, tenantId, g.subscriptionId(), "complimentary_period_granted", d);
            ObjectNode n = JSON.createObjectNode();
            n.put("plan_code", g.planCode());
            n.put("interval", g.interval());
            n.put("next_charge_at", g.periodEnd().toInstant().toString());
            notices.queue(tenantId, "complimentary_period", g.subscriptionId() + ":" + g.periodStart().toInstant(), mode, n);
            log.info("billing complimentary period granted tenant={} {} → {}", tenantId, g.periodStart(), g.periodEnd());
            return g;
        }));
    }

    static OffsetDateTime odt(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type " + v.getClass().getSimpleName());
    }
}
