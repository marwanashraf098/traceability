package com.traceability.billing.entitlements;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.recovery.BillingNotices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6b — what the owner sees and is sent about plan limits. Every method runs on the caller's transaction +
 * tenant context and only where BillingRollout is on for the tenant:
 * <ul>
 *   <li>{@link #forMe} — GET /me: {@code planFeatures} {analytics, bazarPos} (every role, only while refusals are on and
 *       the plan lacks one — hidden nav, the hidden "New bazar"), {@code planLimitNotice} (owner only): {@code restricted}
 *       (effective Free AND over a limit AND refusals on — "upgrade, or choose what to keep") else, with
 *       {@code TRACED_ENTITLEMENTS_NOTICES_ENABLED}, the highest dimension at ≥ 80 % ({@code limit_80} / {@code limit_100}).
 *       Absent otherwise, so every other /me is unchanged.</li>
 *   <li>{@link #usage} — GET /billing's {@code usage}: used / limit per dimension (limit null = unlimited).</li>
 *   <li>{@link #sweepTenant} — the daily 09:45 Cairo sweep: one email per crossing (80 % then 100 %) through
 *       {@link BillingNotices} (key {@code <dimension>:<epoch>}); re-armed only once usage falls below 70 %
 *       ({@code billing_limit_states}, whose ONLY writer this is).</li>
 * </ul>
 */
@Component
public class PlanLimitNotices {

    private static final Logger log = LoggerFactory.getLogger(PlanLimitNotices.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String ME_FEATURES_KEY = "planFeatures";
    public static final String ME_NOTICE_KEY = "planLimitNotice";
    static final int WARN_PERCENT = 80;
    static final int FULL_PERCENT = 100;
    static final int REARM_PERCENT = 70;
    /**
     * The 80 % / 100 % banner and emails are about PIECES only: the user and location limits are small (1–5), so a store
     * using its one allowed location would sit at "100 %" for good. Those two are refused at the moment of adding (with
     * the limit in the message), shown in Settings › Billing's usage bars, and still raise the restricted banner when over.
     */
    static final List<String> NOTICE_DIMENSIONS = List.of(PlanUsage.PIECES);

    private final JdbcTemplate jdbc;
    private final Entitlements entitlements;
    private final EntitlementSettings settings;
    private final BillingRollout rollout;
    private final BillingNotices notices;
    private final ObjectProvider<KashierProvider> kashier;

    public PlanLimitNotices(JdbcTemplate jdbc, Entitlements entitlements, EntitlementSettings settings,
                            BillingRollout rollout, BillingNotices notices, ObjectProvider<KashierProvider> kashier) {
        this.jdbc = jdbc;
        this.entitlements = entitlements;
        this.settings = settings;
        this.rollout = rollout;
        this.notices = notices;
        this.kashier = kashier;
    }

    /** /me's plan keys; {@code bazarAllowed}: may the sidebar show Bazar (false = Bazar POS not in the plan, no live bazar). */
    public record Me(Map<String, Object> features, Map<String, Object> notice, boolean bazarAllowed) {
        static final Me NONE = new Me(null, null, true);
    }

    public Me forMe(UUID tenantId, String role) {
        boolean owner = "owner".equals(role);
        boolean refusing = settings.refusing();
        if (!refusing && !(owner && settings.noticesEnabled())) return Me.NONE;
        if (!rollout.on(tenantId)) return Me.NONE;
        Entitlements.Effective e = entitlements.effective(tenantId);
        Map<String, Object> features = null;
        boolean bazarAllowed = true;
        if (refusing && (!e.features().analytics() || !e.features().bazarPos())) {
            features = new LinkedHashMap<>();
            features.put("analytics", e.features().analytics());
            features.put("bazarPos", e.features().bazarPos());
            if (!e.features().bazarPos()) bazarAllowed = hasLiveBazar(tenantId);
        }
        Map<String, Object> notice = owner ? notice(tenantId, e, refusing) : null;
        return new Me(features, notice, bazarAllowed);
    }

    private boolean hasLiveBazar(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM bazar_events WHERE tenant_id = ? AND status = 'live' AND deleted_at IS NULL)",
            Boolean.class, tenantId));
    }

    private Map<String, Object> notice(UUID tenantId, Entitlements.Effective e, boolean refusing) {
        if (!e.limits().any()) return null;
        Map<String, Object> worst = null;
        double worstPct = -1;
        for (String dim : PlanUsage.DIMENSIONS) {
            Integer limit = e.limits().of(dim);
            if (limit == null) continue;
            long used = PlanUsage.count(jdbc, tenantId, dim);
            if (refusing && e.free() && used > limit) {
                return row("restricted", dim, used, limit);
            }
            if (!NOTICE_DIMENSIONS.contains(dim)) continue;
            double pct = limit == 0 ? (used > 0 ? 1000 : 0) : used * 100.0 / limit;
            if (pct > worstPct) {
                worstPct = pct;
                worst = row(pct >= FULL_PERCENT ? "limit_100" : "limit_80", dim, used, limit);
            }
        }
        if (!settings.noticesEnabled() || worst == null || worstPct < WARN_PERCENT) return null;
        return worst;
    }

    private static Map<String, Object> row(String kind, String dim, long used, int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("dimension", dim);
        m.put("used", used);
        m.put("limit", limit);
        return m;
    }

    /** GET /billing's {@code usage}: {planCode, source, pieces|users|locations: {used, limit}} (limit null = unlimited). */
    public Map<String, Object> usage(UUID tenantId) {
        Entitlements.Effective e = entitlements.effective(tenantId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planCode", e.planCode());
        out.put("source", e.source());
        for (String dim : PlanUsage.DIMENSIONS) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("used", PlanUsage.count(jdbc, tenantId, dim));
            d.put("limit", e.limits().of(dim));
            out.put(dim, d);
        }
        return out;
    }

    /**
     * One tenant of the daily sweep (caller: runAs + a transaction). Returns how many notices were queued. Nothing with
     * notices off or billing off; unlimited dimensions are skipped.
     */
    public int sweepTenant(UUID tenantId) {
        if (!settings.noticesEnabled() || !rollout.on(tenantId)) return 0;
        Entitlements.Effective e = entitlements.effective(tenantId);
        if (!e.limits().any()) return 0;
        String mode = mode();
        int queued = 0;
        for (String dim : NOTICE_DIMENSIONS) {
            Integer limit = e.limits().of(dim);
            if (limit == null || limit <= 0) continue;
            long used = PlanUsage.count(jdbc, tenantId, dim);
            jdbc.update("INSERT INTO billing_limit_states (tenant_id, dimension) VALUES (?, ?) " +
                "ON CONFLICT (tenant_id, dimension) DO NOTHING", tenantId, dim);
            Map<String, Object> st = jdbc.queryForMap(
                "SELECT level, epoch FROM billing_limit_states WHERE tenant_id = ? AND dimension = ? FOR UPDATE",
                tenantId, dim);
            int level = ((Number) st.get("level")).intValue();
            int epoch = ((Number) st.get("epoch")).intValue();
            double pct = used * 100.0 / limit;
            if (pct < REARM_PERCENT) {
                if (level > 0) {
                    jdbc.update("UPDATE billing_limit_states SET level = 0, epoch = epoch + 1, updated_at = now() " +
                        "WHERE tenant_id = ? AND dimension = ?", tenantId, dim);
                }
                continue;
            }
            int target = pct >= FULL_PERCENT ? FULL_PERCENT : (pct >= WARN_PERCENT ? WARN_PERCENT : 0);
            if (target <= level) continue;
            ObjectNode p = JSON.createObjectNode();
            p.put("dimension", dim);
            p.put("used", used);
            p.put("limit", limit);
            if (e.planCode() != null) p.put("plan_code", e.planCode());
            String kind = target == FULL_PERCENT ? "limit_100" : "limit_80";
            if (notices.queue(tenantId, kind, dim + ":" + epoch, mode, p) != null) queued++;
            jdbc.update("UPDATE billing_limit_states SET level = ?, updated_at = now() WHERE tenant_id = ? AND dimension = ?",
                target, tenantId, dim);
        }
        return queued;
    }

    private String mode() {
        KashierProvider k = kashier.getIfAvailable();
        if (k == null || !k.available()) return "live";
        return k.config().mode().name().toLowerCase(Locale.ROOT);
    }

    /** Tenants the sweep looks at: every non-demo tenant (BillingRollout decides per tenant, under its own RLS). */
    public static List<UUID> sweepTenants(JdbcTemplate ownerJdbc) {
        return ownerJdbc.queryForList("SELECT id FROM tenants WHERE NOT is_demo ORDER BY id", UUID.class);
    }

    static void logSwept(int tenants, int queued) {
        if (queued > 0) log.info("plan limit notices queued={} tenants={}", queued, tenants);
    }
}
