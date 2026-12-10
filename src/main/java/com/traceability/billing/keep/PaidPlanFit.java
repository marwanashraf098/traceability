package com.traceability.billing.keep;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.PlanUsage;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Paid plan gate (2026-12-10) — THE "does this paid plan fit the store" check at activation, and the ops mark.
 *
 * <p>{@link #afterActivation} runs in the activation's own transaction (through {@link PlanKeepHook#upgraded}, after
 * the restore, under its savepoint — never blocks a payment): when the store's usage (users, locations, pieces —
 * {@link PlanUsage}) is over the limits of the paid plan it just activated (a first payment or an upgrade), the
 * subscription is marked keep-required ({@link BillingSubscriptionWriter#markKeepRequired}) and FreeGates opens the
 * gate for that plan. Never for Max (no limits), an exempt / demo / review tenant, or a tenant billing isn't on for.
 * A store that was over its paid limits before this shipped has no mark and is never gated by it.
 */
@Component
public class PaidPlanFit {

    private static final Logger log = LoggerFactory.getLogger(PaidPlanFit.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final Entitlements entitlements;

    public PaidPlanFit(JdbcTemplate jdbc, Entitlements entitlements) {
        this.jdbc = jdbc;
        this.entitlements = entitlements;
    }

    public record Usage(long users, long locations, long pieces) {}

    public record Check(String planCode, Entitlements.Limits limits, Usage usage, boolean fits) {}

    /** The tenant's active / past_due paid plan against its usage; null when there is none, or it is out of scope. */
    public Check check(UUID tenantId) {
        if (BillingRollout.exempt(tenantId) || !BillingRollout.includedTenant(jdbc, tenantId)) return null;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT state, plan_code, interval, plan_version "
            + "FROM billing_subscriptions WHERE tenant_id = ?", tenantId);
        if (rows.isEmpty()) return null;
        Map<String, Object> s = rows.get(0);
        String state = (String) s.get("state");
        if (!"active".equals(state) && !"past_due".equals(state)) return null;
        String code = (String) s.get("plan_code");
        Entitlements.Limits limits = entitlements.forPlan(tenantId, code, (String) s.get("interval"),
            s.get("plan_version") == null ? null : ((Number) s.get("plan_version")).intValue()).limits();
        Usage u = new Usage(PlanUsage.count(jdbc, tenantId, PlanUsage.USERS),
            PlanUsage.count(jdbc, tenantId, PlanUsage.LOCATIONS), PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES));
        return new Check(code, limits, u, fits(limits, u));
    }

    public static boolean fits(Entitlements.Limits l, Usage u) {
        if (l == null || !l.any()) return true;
        return (l.users() == null || u.users() <= l.users())
            && (l.locations() == null || u.locations() <= l.locations())
            && (l.pieces() == null || u.pieces() <= l.pieces());
    }

    /** A paid plan was just activated in this transaction: mark keep-required when the store doesn't fit it. */
    public boolean afterActivation(UUID tenantId) {
        Check c = check(tenantId);
        if (c == null || c.fits() || "max".equals(c.planCode())) return false;
        boolean marked = new BillingSubscriptionWriter(jdbc).markKeepRequired(tenantId, "activation");
        if (marked) {
            ledger(tenantId, "keep_required", "system", c, null);
            log.info("paid plan gate: keep required tenant={} plan={} users={} locations={} pieces={}", tenantId,
                c.planCode(), c.usage().users(), c.usage().locations(), c.usage().pieces());
        }
        return marked;
    }

    /** Ops: mark / unmark. Dry run unless {@code apply}. */
    public Map<String, Object> ops(UUID tenantId, boolean keepRequired, boolean apply) {
        Check c = check(tenantId);
        Boolean marked = jdbc.query("SELECT keep_required_at IS NOT NULL FROM billing_subscriptions WHERE tenant_id = ?",
            rs -> rs.next() ? rs.getBoolean(1) : null, tenantId);
        java.util.LinkedHashMap<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("apply", apply);
        out.put("keepRequired", keepRequired);
        out.put("plan", c == null ? null : c.planCode());
        out.put("fits", c == null ? null : c.fits());
        out.put("markedBefore", Boolean.TRUE.equals(marked));
        if (keepRequired && (c == null || "max".equals(c.planCode()))) {
            out.put("code", "NOT_ON_A_GATED_PAID_PLAN");
            return out;
        }
        boolean changed = Boolean.TRUE.equals(marked) != keepRequired;
        out.put("wouldChange", changed);
        if (apply && changed) {
            BillingSubscriptionWriter w = new BillingSubscriptionWriter(jdbc);
            boolean done = keepRequired ? w.markKeepRequired(tenantId, "ops") : w.clearKeepRequired(tenantId);
            if (done) ledger(tenantId, keepRequired ? "keep_required" : "keep_required_cleared", "ops", c, null);
            out.put("changed", done);
            log.info("paid plan gate: ops keep_required={} tenant={} changed={}", keepRequired, tenantId, done);
        }
        return out;
    }

    private void ledger(UUID tenantId, String type, String actorType, Check c, String reason) {
        ObjectNode d = JSON.createObjectNode();
        d.put("source", "ops".equals(actorType) ? "ops" : "activation");
        if (c != null) {
            d.put("plan_code", c.planCode());
            d.put("users", c.usage().users());
            d.put("locations", c.usage().locations());
            d.put("pieces", c.usage().pieces());
            if (c.limits().users() != null) d.put("limit_users", c.limits().users());
            if (c.limits().locations() != null) d.put("limit_locations", c.limits().locations());
            if (c.limits().pieces() != null) d.put("limit_pieces", c.limits().pieces());
        }
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, reason, details) "
            + "SELECT ?, (SELECT id FROM billing_subscriptions WHERE tenant_id = ?), ?, ?, ?, ?::jsonb",
            tenantId, tenantId, type, actorType, reason, d.toString());
    }
}
