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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Kashier S6b — what the owner sees and is sent about plan limits. Every method runs on the caller's transaction +
 * tenant context and only where BillingRollout is on for the tenant:
 * <ul>
 *   <li>{@link #forMe} — GET /me: {@code planFeatures} {analytics, bazarPos} (every role, only while plan features are
 *       refused — {@code TRACED_PLAN_FEATURES_ENFORCED}, default on, independent of the limit switches — and the plan
 *       lacks one: the locked Finances page, the hidden "New bazar"), {@code planLimitNotice} (owner only): {@code restricted}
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

    /**
     * /me's plan keys; {@code bazarAllowed}: may the sidebar show Bazar (false = Bazar POS not in the plan, no live bazar);
     * {@code usage}: {@link #ME_USAGE_KEY} (owner / manager, billing on, a plan that applies — see {@link #forMe}).
     */
    public record Me(Map<String, Object> features, Map<String, Object> notice, boolean bazarAllowed,
                     Map<String, Object> usage) {
        static final Me NONE = new Me(null, null, true, null);
    }

    /** /me's sidebar pieces card: {planCode, state, pieces {used, limit|null}, trialDaysLeft|null}. */
    public static final String ME_USAGE_KEY = "planUsage";
    /** Effective-plan sources the sidebar card shows; exempt / billing_off / error = no card. */
    static final List<String> USAGE_SOURCES = List.of(Entitlements.SOURCE_SUBSCRIPTION, Entitlements.SOURCE_TRIAL,
        Entitlements.SOURCE_FREE, Entitlements.SOURCE_BEFORE_PAID_START);

    public Me forMe(UUID tenantId, String role) {
        return forMe(tenantId, role, null);
    }

    /**
     * /me's plan keys. ONE effective plan and at most ONE count per dimension per call: the notice and the sidebar
     * card ({@code planUsage}) share them, so the card adds no second pieces count; without the notice the card's
     * pieces count comes from a per-tenant 60 s cache (one count per tenant per minute). {@code trialDaysLeft}: the running
     * trial's days left (BillingTrials, already read by /me), or null.
     */
    public Me forMe(UUID tenantId, String role, Long trialDaysLeft) {
        boolean owner = "owner".equals(role);
        boolean wantUsage = owner || "manager".equals(role);
        boolean refusing = settings.refusing();
        boolean wantNotice = refusing || (owner && settings.noticesEnabled());
        // Plan features follow TRACED_PLAN_FEATURES_ENFORCED, never the limit switches (live bug 2026-12-10).
        boolean featuresRefusing = settings.featuresRefusing();
        if (!wantNotice && !wantUsage && !featuresRefusing) return Me.NONE;
        if (!rollout.on(tenantId)) return Me.NONE;
        Entitlements.Effective e = entitlements.effective(tenantId);
        Map<String, Long> counts = new HashMap<>();
        Function<String, Long> count = dim -> counts.computeIfAbsent(dim, d -> PlanUsage.count(jdbc, tenantId, d));
        Map<String, Object> features = null;
        boolean bazarAllowed = true;
        if (featuresRefusing && (!e.features().analytics() || !e.features().bazarPos())) {
            features = new LinkedHashMap<>();
            features.put("analytics", e.features().analytics());
            features.put("bazarPos", e.features().bazarPos());
            if (!e.features().bazarPos()) bazarAllowed = hasLiveBazar(tenantId);
        }
        Map<String, Object> notice = owner && wantNotice ? notice(e, refusing, count) : null;
        Map<String, Object> usage = null;
        if (wantUsage && USAGE_SOURCES.contains(e.source())) {
            // The sidebar card's pieces count: the notice's count when it ran in this request (fresh — it refreshes
            // the cache), else the tenant's cached count (≤ usageCacheTtl old), else one count.
            Long fresh = counts.get(PlanUsage.PIECES);
            long pieces = fresh != null ? cachePut(tenantId, fresh) : cachedPieces(tenantId);
            usage = usage(e, pieces, trialDaysLeft);
        }
        return new Me(features, notice, bazarAllowed, usage);
    }

    // ── /me planUsage cache (billing restyle review, 2026-12-07) ────────────────────────────────────────────────
    // Per tenant, in memory, TTL only (default 60 s): /me is hot and the pieces count is the expensive one. Not
    // invalidated on receiving / piece moves — a correct invalidation would have to run after commit from the ledger's
    // hot path; the card is display only and a minute old at most. The notice never reads it (always fresh).

    private record CachedCount(long value, long atNanos) {}

    private final java.util.concurrent.ConcurrentHashMap<UUID, CachedCount> usageCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private volatile java.time.Duration usageCacheTtl = java.time.Duration.ofSeconds(60);
    private volatile java.util.function.LongSupplier nanoClock = System::nanoTime;

    @org.springframework.beans.factory.annotation.Value("${traced.billing.plan-usage-cache-seconds:60}")
    void setUsageCacheSeconds(long seconds) {
        this.usageCacheTtl = java.time.Duration.ofSeconds(Math.max(0, seconds));
    }

    /** Tests: a fake monotonic clock (nanoseconds). */
    void setNanoClock(java.util.function.LongSupplier clock) {
        this.nanoClock = clock;
    }

    private long cachedPieces(UUID tenantId) {
        CachedCount c = usageCache.get(tenantId);
        long now = nanoClock.getAsLong();
        if (c != null && now - c.atNanos() < usageCacheTtl.toNanos()) return c.value();
        return cachePut(tenantId, PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES));
    }

    private long cachePut(UUID tenantId, long value) {
        long now = nanoClock.getAsLong();
        if (usageCache.size() > 10_000) {
            long ttl = usageCacheTtl.toNanos();
            usageCache.entrySet().removeIf(en -> now - en.getValue().atNanos() >= ttl);
        }
        usageCache.put(tenantId, new CachedCount(value, now));
        return value;
    }

    private static Map<String, Object> usage(Entitlements.Effective e, long piecesUsed, Long trialDaysLeft) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planCode", e.planCode());
        out.put("state", e.source());
        Map<String, Object> pieces = new LinkedHashMap<>();
        pieces.put("used", piecesUsed);
        pieces.put("limit", e.limits().pieces());
        out.put("pieces", pieces);
        out.put("trialDaysLeft", Entitlements.SOURCE_TRIAL.equals(e.source()) ? trialDaysLeft : null);
        return out;
    }

    private boolean hasLiveBazar(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM bazar_events WHERE tenant_id = ? AND status = 'live' AND deleted_at IS NULL)",
            Boolean.class, tenantId));
    }

    private Map<String, Object> notice(Entitlements.Effective e, boolean refusing, Function<String, Long> count) {
        if (!e.limits().any()) return null;
        if (refusing && e.free()) {
            // restricted: the first dimension over (kind / dimension / used / limit as before) plus EVERY dimension
            // over ({@code over}, in DIMENSIONS order) and the plan, so the bar can list them all.
            List<Map<String, Object>> over = new ArrayList<>();
            for (String dim : PlanUsage.DIMENSIONS) {
                Integer limit = e.limits().of(dim);
                if (limit == null) continue;
                long used = count.apply(dim);
                if (used > limit) over.add(dimension(dim, used, limit));
            }
            if (!over.isEmpty()) {
                Map<String, Object> first = over.get(0);
                Map<String, Object> r = row("restricted", (String) first.get("dimension"),
                    (Long) first.get("used"), (Integer) first.get("limit"));
                r.put("planCode", e.planCode());
                r.put("over", over);
                return r;
            }
        }
        Map<String, Object> worst = null;
        double worstPct = -1;
        for (String dim : NOTICE_DIMENSIONS) {
            Integer limit = e.limits().of(dim);
            if (limit == null) continue;
            long used = count.apply(dim);
            double pct = limit == 0 ? (used > 0 ? 1000 : 0) : used * 100.0 / limit;
            if (pct > worstPct) {
                worstPct = pct;
                worst = row(pct >= FULL_PERCENT ? "limit_100" : "limit_80", dim, used, limit);
            }
        }
        if (!settings.noticesEnabled() || worst == null || worstPct < WARN_PERCENT) return null;
        return worst;
    }

    private static Map<String, Object> dimension(String dim, long used, int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dimension", dim);
        m.put("used", used);
        m.put("limit", limit);
        return m;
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
