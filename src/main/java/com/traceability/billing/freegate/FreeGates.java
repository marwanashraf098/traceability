package com.traceability.billing.freegate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.PlanUsage;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.keep.PlanKeep;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.inventory.PieceShopifyRules;
import com.traceability.inventory.PlanHoldShopifySync;
import com.traceability.tenancy.TenantContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Free plan gate (2026-12-10, {@code TRACED_BILLING_FREE_GATE_ENABLED}) — THE gate rule and the ONE writer of
 * {@code billing_free_gates}. A tenant is GATED while: the switch is on, its effective plan is Free (Entitlements —
 * so never an exempt / demo / review tenant, never billing-off), it moved to Free (a {@code free} subscription row, or
 * a row-less tenant past its paid-start deadline), it is over a Free limit (users, locations or pieces) and the gate of
 * this stay on Free is still {@code open} (the owner hasn't confirmed and the default hasn't run).
 *
 * <p>Everything runs on the caller's JdbcTemplate (transaction + tenant context), except {@link #gatedForRequest},
 * which opens its own read-write transaction for the request filter.
 */
@Service
public class FreeGates {

    private static final Logger log = LoggerFactory.getLogger(FreeGates.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String ME_KEY = "freeGate";
    public static final Duration REMIND_EVERY = Duration.ofHours(1);
    private static final long NOT_GATED_CACHE_MS = 30_000;
    private static final List<String> PLAN_ORDER = List.of("plus", "pro", "max");

    private final JdbcTemplate jdbc;
    private final FreeGateSettings settings;
    private final Entitlements entitlements;
    private final PlanKeep keep;
    private final BillingNotices notices;
    private final ObjectProvider<KashierProvider> kashier;
    private final TransactionTemplate tx;
    private final Map<UUID, Long> notGatedUntil = new ConcurrentHashMap<>();
    /** The bar's Shopify reduction, per tenant: {@link #SHOPIFY_DOWN_TTL} (it costs a few reads per held piece). */
    private final Map<UUID, Map<String, Object>> shopifyDownCache = new ConcurrentHashMap<>();
    static final Duration SHOPIFY_DOWN_TTL = Duration.ofSeconds(60);
    private PlanHoldShopifySync planHoldShopify;
    private com.traceability.billing.plan.PlanChangeSettings planChanges;
    private Clock clock = Clock.systemUTC();

    public FreeGates(JdbcTemplate jdbc, FreeGateSettings settings, Entitlements entitlements, PlanKeep keep,
                     BillingNotices notices, ObjectProvider<KashierProvider> kashier, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.entitlements = entitlements;
        this.keep = keep;
        this.notices = notices;
        this.kashier = kashier;
        this.tx = new TransactionTemplate(txm);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    void setPlanHoldShopifySync(PlanHoldShopifySync planHoldShopify) {
        this.planHoldShopify = planHoldShopify;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanChangeSettings(com.traceability.billing.plan.PlanChangeSettings planChanges) {
        this.planChanges = planChanges;
    }

    /**
     * Paid plan gate's "Skip all of this" panel: true when an immediate upgrade can be bought right now — plan changes
     * on (not a dry run) and Kashier configured. Since 2026-12-11 a store without a usable saved card pays the
     * difference on Kashier's hosted page, so a card is no longer needed. Otherwise the panel says "Need a bigger plan?
     * Contact us on WhatsApp".
     */
    public boolean upgradesAvailable(UUID tenantId) {
        if (planChanges == null || !planChanges.enabled() || planChanges.dryRun()) return false;
        KashierProvider k = kashier == null ? null : kashier.getIfAvailable();
        return k != null && k.available();
    }

    /**
     * The plans the gate offers ("Skip all of this"): every paid plan on Free; on a paid gate only the plans above
     * the gated one (an upgrade). Same shape as {@link #plans}.
     */
    public List<Map<String, Object>> plansFor(Gate g, Counts c) {
        List<Map<String, Object>> all = plans(c);
        if (g == null || !g.paid()) return all;
        int from = PLAN_ORDER.indexOf(g.planCode());
        return all.stream().filter(p -> PLAN_ORDER.indexOf((String) p.get("code")) > from).toList();
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
        notGatedUntil.clear();
    }

    public FreeGateSettings settings() { return settings; }

    public TransactionTemplate tx() { return tx; }

    // ── the gate row ────────────────────────────────────────────────────────────

    /**
     * The gate row. {@code planCode} 'free' = the Free plan gate (V289); 'plus' / 'pro' = the paid plan gate (V290):
     * the store activated that plan while over its limits ({@code freeSince} then holds keep_required_at), with the
     * owner's user / location picks ({@code keptUserIds} / {@code keptLocationIds}, filled with the default when the
     * gate opens; null on Free — the owner and the main warehouse).
     */
    public record Gate(UUID tenantId, Instant freeSince, Instant openedAt, Instant hideAt, Instant defaultAt,
                       String state, int step, UUID keptLocationId, Instant confirmedAt, UUID confirmedBy,
                       Instant shopifyAppliedAt, Instant lastRemindedAt, String planCode, String planInterval,
                       Integer planVersion, List<UUID> keptUserIds, List<UUID> keptLocationIds) {
        public boolean open() { return "open".equals(state); }
        public boolean applied() { return "confirmed".equals(state) || "defaulted".equals(state); }
        public boolean paid() { return planCode != null && !"free".equals(planCode); }
    }

    public record Counts(long users, long locations, long pieces) {}

    /**
     * The gate of the tenant's CURRENT stay on Free, opening it (state open) the first time the tenant is seen on Free
     * and over a limit; null when the switch is off, the tenant isn't on Free, or it is on Free within the limits and
     * has no gate. A gate of an earlier stay is started again. A tenant that left Free has its gate cleared ('paid').
     */
    public Gate current(UUID tenantId) {
        if (!settings.enabled()) return null;
        Map<String, Object> sub = jdbc.queryForList(
            "SELECT state, downgraded_at, plan_code, interval, plan_version, keep_required_at "
            + "FROM billing_subscriptions WHERE tenant_id = ?", tenantId)
            .stream().findFirst().orElse(null);
        Gate row = load(tenantId);
        String subState = sub == null ? null : (String) sub.get("state");
        if (("active".equals(subState) || "past_due".equals(subState)) && sub.get("keep_required_at") != null
                && !"max".equals(sub.get("plan_code"))) {
            return currentPaid(tenantId, sub, row);
        }
        if (subState != null && !"free".equals(subState)) {
            if (row != null && !"cleared".equals(row.state())) {
                // A paid gate whose mark ops took off (same plan still active) → unmarked; anything else → paid.
                String reason = row.paid() && row.planCode().equals(sub.get("plan_code")) ? "unmarked" : "paid";
                writing(() -> clear(tenantId, reason));
            }
            return null;
        }
        Entitlements.Effective eff = entitlements.effective(tenantId);
        if (!Entitlements.SOURCE_FREE.equals(eff.source())) return null;   // exempt / off / before paid start / error
        Instant freeSince = sub != null ? PlanKeep.instant(sub.get("downgraded_at"))
            : BillingLaunch.paidStartDeadline(jdbc, tenantId);
        if (freeSince == null) return null;
        if (row != null && row.freeSince().equals(freeSince) && !row.paid()) return row;
        if (!over(tenantId, eff.limits())) return null;
        Instant now = clock.instant();
        Instant hideAt = freeSince.plus(settings.hideDelay());
        Instant defaultAt = hideAt.isAfter(now.plus(settings.hideDelay())) ? hideAt : now.plus(settings.hideDelay());
        writing(() -> jdbc.update("""
                INSERT INTO billing_free_gates (tenant_id, free_since, opened_at, hide_at, default_at, state, step)
                VALUES (?, ?, ?, ?, ?, 'open', 1)
                ON CONFLICT (tenant_id) DO UPDATE SET free_since = EXCLUDED.free_since, opened_at = EXCLUDED.opened_at,
                       hide_at = EXCLUDED.hide_at, default_at = EXCLUDED.default_at, state = 'open', step = 1,
                       kept_location_id = NULL, confirmed_at = NULL, confirmed_by = NULL, shopify_applied_at = NULL,
                       cleared_at = NULL, cleared_reason = NULL, plan_code = 'free', plan_interval = NULL,
                       plan_version = NULL, kept_user_ids = NULL, kept_location_ids = NULL, updated_at = now()
                 WHERE billing_free_gates.free_since <> EXCLUDED.free_since OR billing_free_gates.plan_code <> 'free'
                """, tenantId, ts(freeSince), ts(now), ts(hideAt), ts(defaultAt)));
        log.info("free gate opened tenant={} free_since={} hide_at={} default_at={}", tenantId, freeSince, hideAt,
            defaultAt);
        return load(tenantId);
    }

    /**
     * Paid plan gate (2026-12-10): the subscription is marked keep-required (PaidPlanFit at activation, or ops) — the
     * gate of THIS mark (key = keep_required_at + plan), opened the first time the store is seen over the plan's
     * limits; hide time = opened + the delay (the default runs then too). Never for an exempt / billing-off tenant.
     * The owner's user / location picks start as the default (PlanKeep's ranking, up to the plan's limits).
     */
    private Gate currentPaid(UUID tenantId, Map<String, Object> sub, Gate row) {
        Entitlements.Effective eff = entitlements.effective(tenantId);
        if (!Entitlements.SOURCE_SUBSCRIPTION.equals(eff.source())) return null;   // exempt / off / error
        Instant since = PlanKeep.instant(sub.get("keep_required_at"));
        String code = (String) sub.get("plan_code");
        if (row != null && row.paid() && row.freeSince().equals(since) && code.equals(row.planCode())) return row;
        if (!over(tenantId, eff.limits())) {
            if (row != null && !"cleared".equals(row.state())) writing(() -> clear(tenantId, "plan_changed"));
            return null;
        }
        Instant now = clock.instant();
        Instant hideAt = now.plus(settings.hideDelay());
        String interval = (String) sub.get("interval");
        Integer version = sub.get("plan_version") == null ? null : ((Number) sub.get("plan_version")).intValue();
        UUID owner = firstOwner(tenantId);
        List<UUID> users = keep.defaultKeptUsers(tenantId, owner, eff.limits().users());
        List<UUID> locations = keep.defaultKeptLocations(tenantId, eff.limits().locations());
        writing(() -> jdbc.update("""
                INSERT INTO billing_free_gates (tenant_id, free_since, opened_at, hide_at, default_at, state, step,
                                                plan_code, plan_interval, plan_version, kept_user_ids, kept_location_ids)
                VALUES (?, ?, ?, ?, ?, 'open', 1, ?, ?, ?, ?::uuid[], ?::uuid[])
                ON CONFLICT (tenant_id) DO UPDATE SET free_since = EXCLUDED.free_since, opened_at = EXCLUDED.opened_at,
                       hide_at = EXCLUDED.hide_at, default_at = EXCLUDED.default_at, state = 'open', step = 1,
                       kept_location_id = NULL, confirmed_at = NULL, confirmed_by = NULL, shopify_applied_at = NULL,
                       cleared_at = NULL, cleared_reason = NULL, plan_code = EXCLUDED.plan_code,
                       plan_interval = EXCLUDED.plan_interval, plan_version = EXCLUDED.plan_version,
                       kept_user_ids = EXCLUDED.kept_user_ids, kept_location_ids = EXCLUDED.kept_location_ids,
                       updated_at = now()
                 WHERE billing_free_gates.free_since <> EXCLUDED.free_since
                    OR billing_free_gates.plan_code <> EXCLUDED.plan_code
                """, tenantId, ts(since), ts(now), ts(hideAt), ts(hideAt), code, interval, version,
                uuidArray(users), uuidArray(locations)));
        log.info("paid plan gate opened tenant={} plan={} hide_at={}", tenantId, code, hideAt);
        return load(tenantId);
    }

    /** A Postgres uuid[] literal ({@code ?::uuid[]}); ids are UUIDs, never user text. */
    public static String uuidArray(java.util.Collection<UUID> ids) {
        StringBuilder b = new StringBuilder("{");
        for (UUID id : ids) b.append(b.length() > 1 ? "," : "").append(id);
        return b.append('}').toString();
    }

    private UUID firstOwner(UUID tenantId) {
        return jdbc.query("SELECT id FROM users WHERE tenant_id = ? AND role = 'owner' AND active "
            + "ORDER BY created_at LIMIT 1", rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
    }

    /**
     * A write of the gate row from {@link #current}: in the caller's transaction, or — when the caller's transaction
     * is read-only (GET /me) — in its own transaction under the same tenant (committed before the caller reads on).
     */
    private void writing(Runnable write) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            write.run();
            return;
        }
        TransactionTemplate own = new TransactionTemplate(tx.getTransactionManager());
        own.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        own.executeWithoutResult(s -> write.run());
    }

    /** Gated right now (see the class doc). Caller's transaction. */
    public boolean gated(UUID tenantId) {
        Gate g = current(tenantId);
        return g != null && g.open() && over(tenantId, gateLimits(tenantId, g));
    }

    /**
     * For the request filter: its own transaction under the tenant. A "not gated" answer is cached for 30 s per tenant
     * (a Free store within its limits would otherwise count pieces on every request); a gated answer is never cached,
     * so paying or confirming lifts the gate on the very next request.
     */
    public boolean gatedForRequest(UUID tenantId) {
        if (!settings.enabled()) return false;
        Long until = notGatedUntil.get(tenantId);
        if (until != null && until > System.currentTimeMillis()) return false;
        boolean gated = Boolean.TRUE.equals(TenantContext.runAs(tenantId, () -> tx.execute(s -> gated(tenantId))));
        if (!gated) notGatedUntil.put(tenantId, System.currentTimeMillis() + NOT_GATED_CACHE_MS);
        else notGatedUntil.remove(tenantId);
        return gated;
    }

    /** Forget a cached "not gated" (a state change of this tenant). */
    public void invalidate(UUID tenantId) {
        notGatedUntil.remove(tenantId);
        shopifyDownCache.remove(tenantId);
    }

    public Gate load(UUID tenantId) {
        return jdbc.query("SELECT * FROM billing_free_gates WHERE tenant_id = ?", rs -> rs.next()
            ? new Gate(tenantId, inst(rs.getTimestamp("free_since")), inst(rs.getTimestamp("opened_at")),
                inst(rs.getTimestamp("hide_at")), inst(rs.getTimestamp("default_at")), rs.getString("state"),
                rs.getInt("step"), rs.getObject("kept_location_id", UUID.class), inst(rs.getTimestamp("confirmed_at")),
                rs.getObject("confirmed_by", UUID.class), inst(rs.getTimestamp("shopify_applied_at")),
                inst(rs.getTimestamp("last_reminded_at")), rs.getString("plan_code"), rs.getString("plan_interval"),
                (Integer) rs.getObject("plan_version"), uuidList(rs.getArray("kept_user_ids")),
                uuidList(rs.getArray("kept_location_ids")))
            : null, tenantId);
    }

    private static List<UUID> uuidList(java.sql.Array a) throws java.sql.SQLException {
        if (a == null) return null;
        List<UUID> out = new ArrayList<>();
        for (Object o : (Object[]) a.getArray()) out.add((UUID) o);
        return out;
    }

    private void clear(UUID tenantId, String reason) {
        int n = jdbc.update("UPDATE billing_free_gates SET state = 'cleared', cleared_at = now(), cleared_reason = ?, "
            + "updated_at = now() WHERE tenant_id = ? AND state <> 'cleared'", reason, tenantId);
        if (n > 0) {
            invalidate(tenantId);
            log.info("free gate cleared tenant={} reason={}", tenantId, reason);
        }
    }

    // ── limits and counts ───────────────────────────────────────────────────────

    public Entitlements.Limits freeLimits(UUID tenantId) {
        return entitlements.forPlan(tenantId, "free", "month", null).limits();
    }

    /** The limits the gate keeps the store within: the paid plan's (paid gate), else Free's. */
    public Entitlements.Limits gateLimits(UUID tenantId, Gate g) {
        if (g == null || !g.paid()) return freeLimits(tenantId);
        return entitlements.forPlan(tenantId, g.planCode(), g.planInterval(), g.planVersion()).limits();
    }

    public Counts counts(UUID tenantId) {
        return new Counts(PlanUsage.count(jdbc, tenantId, PlanUsage.USERS),
            PlanUsage.count(jdbc, tenantId, PlanUsage.LOCATIONS), PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES));
    }

    boolean over(UUID tenantId, Entitlements.Limits limits) {
        if (limits == null || !limits.any()) return false;
        Counts c = counts(tenantId);
        return (limits.users() != null && c.users() > limits.users())
            || (limits.locations() != null && c.locations() > limits.locations())
            || (limits.pieces() != null && c.pieces() > limits.pieces());
    }

    /** Paid plans (monthly, latest version) with what each would still remove, smallest first. */
    public List<Map<String, Object>> plans(Counts c) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> catalog = Entitlements.catalog(jdbc);
        for (String code : PLAN_ORDER) {
            for (Map<String, Object> p : catalog) {
                if (!code.equals(p.get("code")) || !"month".equals(p.get("interval"))) continue;
                Long pl = limit(p, "pieces"), ul = limit(p, "users"), ll = limit(p, "locations");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("code", code);
                m.put("interval", "month");
                m.put("amountMinor", ((Number) p.get("amount_minor")).longValue());
                // 2026-12-11: the yearly price of the same plan (the gate's Monthly / Yearly toggle).
                for (Map<String, Object> y : catalog) {
                    if (code.equals(y.get("code")) && "year".equals(y.get("interval"))) {
                        m.put("amountYearMinor", ((Number) y.get("amount_minor")).longValue());
                    }
                }
                Map<String, Object> lim = new LinkedHashMap<>();
                lim.put("pieces", pl);
                lim.put("users", ul);
                lim.put("locations", ll);
                m.put("limits", lim);
                Map<String, Object> removes = new LinkedHashMap<>();
                removes.put("users", ul == null ? 0 : Math.max(0, c.users() - ul));
                removes.put("locations", ll == null ? 0 : Math.max(0, c.locations() - ll));
                removes.put("pieces", pl == null ? 0 : Math.max(0, c.pieces() - pl));
                m.put("removes", removes);
                m.put("fits", removes.values().stream().allMatch(v -> ((Number) v).longValue() == 0));
                out.add(m);
            }
        }
        return out;
    }

    /** The smallest paid plan that keeps everything the store has today (the largest when none does). */
    public Map<String, Object> recommended(List<Map<String, Object>> plans) {
        for (Map<String, Object> p : plans) if (Boolean.TRUE.equals(p.get("fits"))) return p;
        return plans.isEmpty() ? null : plans.get(plans.size() - 1);
    }

    private static Long limit(Map<String, Object> plan, String key) {
        try {
            var n = JSON.readTree((String) plan.get("limits")).path(key);
            return n.isNumber() ? n.longValue() : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ── /me ─────────────────────────────────────────────────────────────────────

    /**
     * /me {@code freeGate}: {@code setup} (the owner, while gated), {@code waiting} (a manager / worker while gated),
     * {@code scheduled} (owner / manager from the confirm until hide time). Absent otherwise.
     */
    public Map<String, Object> forMe(UUID tenantId, UUID userId, String role) {
        Gate g = current(tenantId);
        if (g == null) return null;
        Instant now = clock.instant();
        Map<String, Object> out = new LinkedHashMap<>();
        if (g.open() && over(tenantId, gateLimits(tenantId, g))) {
            Counts c = counts(tenantId);
            out.put("planCode", g.planCode());
            out.put("state", "owner".equals(role) ? "setup" : "waiting");
            out.put("hideAt", (g.hideAt().isAfter(now) ? g.hideAt() : now).toString());
            out.put("defaultAt", g.defaultAt().toString());
            if ("owner".equals(role)) {
                out.put("step", g.step());
                Map<String, Object> plan = recommended(plansFor(g, c));
                if (plan != null) out.put("recommendedPlan", Map.of("code", plan.get("code"),
                    "amountMinor", plan.get("amountMinor"), "interval", "month"));
                out.put("counts", Map.of("users", c.users(), "locations", c.locations(), "pieces", c.pieces()));
            } else {
                out.put("ownerName", ownerName(tenantId));
                if (g.lastRemindedAt() != null) out.put("remindedAt", g.lastRemindedAt().toString());
            }
            return out;
        }
        if (g.applied() && g.shopifyAppliedAt() == null && g.hideAt().isAfter(now)
                && ("owner".equals(role) || "manager".equals(role))) {
            out.put("state", "scheduled");
            out.put("hideAt", g.hideAt().toString());
            long down = shopifyReduction(tenantId);
            if (down <= 0) return null;   // nothing will go down in Shopify → no Shopify warning
            out.put("heldPieces", down);  // the bar's N: units Shopify actually loses at hide time
            out.put("canPay", "owner".equals(role));
            return out;
        }
        return null;
    }

    public String ownerName(UUID tenantId) {
        return jdbc.query("SELECT name FROM users WHERE tenant_id = ? AND role = 'owner' AND active "
            + "ORDER BY created_at LIMIT 1", rs -> rs.next() ? rs.getString(1) : null, tenantId);
    }

    /** Pieces held by the plan right now — what Shopify goes down by at hide time. */
    public long heldPieces(UUID tenantId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
            Long.class, tenantId);
        return n == null ? 0 : n;
    }

    /**
     * What Shopify's Traced Main location actually loses at hide time: the held pieces Shopify counts there today —
     * {@link PieceShopifyRules#countedAtMain}, the SAME rule {@link PlanHoldShopifySync#claim} applies when it builds the
     * −N — and 0 while the plan-hold Shopify switch is off. Total + per variant; cached {@link #SHOPIFY_DOWN_TTL}.
     */
    public long shopifyReduction(UUID tenantId) {
        Object t = shopifyDown(tenantId).get("total");
        return t == null ? 0 : ((Number) t).longValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> shopifyDown(UUID tenantId) {
        long nowMs = clock.millis();
        Map<String, Object> hit = shopifyDownCache.get(tenantId);
        if (hit != null && ((Number) hit.get("until")).longValue() > nowMs) return hit;
        Map<String, Long> perVariant = new java.util.HashMap<>();
        long total = 0;
        if (planHoldShopify != null && planHoldShopify.enabled()) {
            List<Map<String, Object>> held = jdbc.queryForList(
                "SELECT id, variant_id FROM pieces WHERE tenant_id = ? AND status = 'plan_held'", tenantId);
            for (Map<String, Object> r : held) {
                if (!PieceShopifyRules.countedAtMain(jdbc, tenantId, (String) r.get("id")).write()) continue;
                perVariant.merge(r.get("variant_id").toString(), 1L, Long::sum);
                total++;
            }
        }
        Map<String, Object> out = new java.util.HashMap<>();
        out.put("total", total);
        out.put("perVariant", perVariant);
        out.put("until", nowMs + SHOPIFY_DOWN_TTL.toMillis());
        shopifyDownCache.put(tenantId, out);
        return out;
    }

    /** "See which": per variant — held, what Traced counts at the main warehouse today, what Shopify loses
     *  ({@link #shopifyReduction}'s rule) and the main count after hide time. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> heldByVariant(UUID tenantId) {
        Map<String, Long> down = (Map<String, Long>) shopifyDown(tenantId).get("perVariant");
        UUID main = KeepPieceRules.mainLocation(jdbc, tenantId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT v.id AS variant_id, pr.title AS product_title, v.title AS variant_title, v.sku,
                       count(*) FILTER (WHERE p.status = 'plan_held') AS held,
                       count(*) FILTER (WHERE p.status IN ('available', 'plan_held') AND p.current_location_id = ?)
                           AS at_main
                  FROM pieces p JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id
                  JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = v.tenant_id
                 WHERE p.tenant_id = ? AND p.status IN ('available', 'plan_held')
                 GROUP BY v.id, pr.title, v.title, v.sku
                HAVING count(*) FILTER (WHERE p.status = 'plan_held') > 0
                 ORDER BY held DESC, pr.title, v.title
                """, main, tenantId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long held = ((Number) r.get("held")).longValue();
            long today = ((Number) r.get("at_main")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("variantId", r.get("variant_id").toString());
            m.put("productTitle", r.get("product_title"));
            m.put("variantTitle", r.get("variant_title"));
            m.put("sku", r.get("sku"));
            long shopifyDown = down.getOrDefault(r.get("variant_id").toString(), 0L);
            m.put("held", held);
            m.put("shopifyDown", shopifyDown);
            m.put("shopifyToday", today);
            m.put("shopifyAfter", Math.max(0, today - shopifyDown));
            out.add(m);
        }
        return out;
    }

    // ── owner actions ───────────────────────────────────────────────────────────

    /** Locks and returns the open gate, or throws GATE_NOT_OPEN. */
    private Gate lockOpen(UUID tenantId) {
        Gate g = current(tenantId);
        if (g == null || !g.open()) throw new FreeGateException(FreeGateException.Code.GATE_NOT_OPEN);
        jdbc.queryForList("SELECT 1 FROM billing_free_gates WHERE tenant_id = ? FOR UPDATE", tenantId);
        return load(tenantId);
    }

    public void saveStep(UUID tenantId, int step) {
        if (step < 1 || step > 4) throw new FreeGateException(FreeGateException.Code.INVALID_STEP);
        lockOpen(tenantId);
        jdbc.update("UPDATE billing_free_gates SET step = ?, updated_at = now() WHERE tenant_id = ?", step, tenantId);
    }

    /**
     * Step 4: the owner confirms. Refused while the piece choice doesn't fit Free or the box isn't ticked — never for
     * a busy location (2026-12-10): every other location is archived and its blockers resolved (LocationBlockers —
     * preparing transfers cancelled, bazars ended, in-transit pieces held on arrival). Holds, sign-outs and archives
     * apply now; Shopify only at hide time (now when it passed).
     */
    public Map<String, Object> confirm(UUID tenantId, UUID ownerId, boolean acknowledged) {
        if (!acknowledged) throw new FreeGateException(FreeGateException.Code.ACK_REQUIRED);
        Gate g = lockOpen(tenantId);
        UUID kept = KeepPieceRules.keptLocation(jdbc, tenantId);
        if (kept == null) throw new FreeGateException(FreeGateException.Code.NO_MAIN_WAREHOUSE);
        Entitlements.Limits limits = gateLimits(tenantId, g);
        long pieceLimit = limits.pieces() == null ? Long.MAX_VALUE : limits.pieces();
        KeepPieceRules.Plan plan = KeepPieceRules.plan(jdbc, tenantId, pieceLimit);
        if (!plan.fits()) throw new FreeGateException(FreeGateException.Code.CHOICE_DOES_NOT_FIT);
        boolean shopifyNow = !clock.instant().isBefore(g.hideAt());
        Set<UUID> keptLocations = KeepPieceRules.keptLocations(jdbc, tenantId);
        Set<String> aside = new LinkedHashSet<>(plan.aside());
        aside.addAll(KeepPieceRules.availableElsewhere(jdbc, tenantId, keptLocations));
        PlanKeep.GateOutcome o = keep.applyGate(tenantId, keyPrefix(g) + g.freeSince().getEpochSecond() + ":confirm",
            ownerId, keptUsers(tenantId, g, ownerId), keptLocations, aside, shopifyNow, g.planCode());
        jdbc.update("""
                UPDATE billing_free_gates SET state = 'confirmed', confirmed_at = now(), confirmed_by = ?,
                       kept_location_id = ?, shopify_applied_at = CASE WHEN ? THEN now() END, step = 4,
                       updated_at = now()
                 WHERE tenant_id = ? AND state = 'open'
                """, ownerId, kept, shopifyNow, tenantId);
        invalidate(tenantId);
        log.info("free gate confirmed tenant={} held={} signed_out={} archived={} shopify={}", tenantId, o.held(),
            o.deactivated(), o.archived(), shopifyNow ? "now" : "at " + g.hideAt());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("held", o.held());
        out.put("signedOut", o.deactivated());
        out.put("archived", o.archived());
        out.put("hideAt", g.hideAt().toString());
        out.put("shopifyNow", shopifyNow);
        return out;
    }

    /**
     * Settings › Billing on Free (after the gate): the changed piece choice is applied now — newly put-aside pieces
     * held, pieces now kept released; Shopify follows only once hide time passed for this gate.
     */
    public Map<String, Object> reapply(UUID tenantId, UUID ownerId) {
        Gate g = current(tenantId);
        if (g == null || !g.applied()) throw new FreeGateException(FreeGateException.Code.GATE_NOT_APPLIED);
        jdbc.queryForList("SELECT 1 FROM billing_free_gates WHERE tenant_id = ? FOR UPDATE", tenantId);
        g = load(tenantId);
        Entitlements.Limits limits = gateLimits(tenantId, g);
        long pieceLimit = limits.pieces() == null ? Long.MAX_VALUE : limits.pieces();
        KeepPieceRules.Plan plan = KeepPieceRules.plan(jdbc, tenantId, pieceLimit);
        if (!plan.fits()) throw new FreeGateException(FreeGateException.Code.CHOICE_DOES_NOT_FIT);
        Set<UUID> keptLocations = KeepPieceRules.keptLocations(jdbc, tenantId);
        Set<String> aside = new LinkedHashSet<>(plan.aside());
        aside.addAll(KeepPieceRules.availableElsewhere(jdbc, tenantId, keptLocations));
        boolean shopifyNow = g.shopifyAppliedAt() != null;
        PlanKeep.GateOutcome o = keep.applyGate(tenantId, keyPrefix(g) + "reapply:" + UUID.randomUUID(), ownerId,
            keptUsers(tenantId, g, ownerId), keptLocations, aside, shopifyNow, g.planCode());
        shopifyDownCache.remove(tenantId);   // the bar's N follows the new holds at once
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("held", o.held());
        out.put("released", o.released());
        out.put("heldPieces", heldPieces(tenantId));
        return out;
    }

    // ── paid plan gate: the owner's user / location picks ───────────────────────

    /** Keep-run key prefix: free_gate:… for the Free gate, plan_gate:<plan>:… for a paid one. */
    static String keyPrefix(Gate g) {
        return g.paid() ? "plan_gate:" + g.planCode() + ":" : "free_gate:";
    }

    /**
     * Users kept by the gate: on Free the acting owner only; on a paid plan the owner's pick (the default ranking
     * until they pick — {@link #currentPaid}), always with the acting owner, never more than the plan allows.
     */
    public Set<UUID> keptUsers(UUID tenantId, Gate g, UUID owner) {
        Set<UUID> out = new LinkedHashSet<>();
        if (owner != null) out.add(owner);
        if (g == null || !g.paid() || g.keptUserIds() == null) return out;
        Integer limit = gateLimits(tenantId, g).users();
        Set<UUID> active = new java.util.HashSet<>(jdbc.queryForList(
            "SELECT id FROM users WHERE tenant_id = ? AND active", UUID.class, tenantId));
        for (UUID u : g.keptUserIds()) {
            if (limit != null && out.size() >= limit) break;
            if (active.contains(u)) out.add(u);
        }
        return out;
    }

    /** True when the gate's plan lets the owner pick users / locations (more than one allowed). */
    public boolean canPickUsers(UUID tenantId, Gate g) {
        Integer l = gateLimits(tenantId, g).users();
        return g != null && g.paid() && (l == null || l > 1);
    }

    public boolean canPickLocations(UUID tenantId, Gate g) {
        Integer l = gateLimits(tenantId, g).locations();
        return g != null && g.paid() && (l == null || l > 1);
    }

    /** Step 1 on a paid plan with more than one user: the users to keep (the owner is always kept). */
    public List<UUID> saveUsers(UUID tenantId, UUID ownerId, List<UUID> userIds) {
        Gate g = lockOpen(tenantId);
        if (!canPickUsers(tenantId, g)) throw new FreeGateException(FreeGateException.Code.USERS_NOT_PICKABLE);
        Set<UUID> active = new java.util.HashSet<>(jdbc.queryForList(
            "SELECT id FROM users WHERE tenant_id = ? AND active", UUID.class, tenantId));
        Set<UUID> kept = new LinkedHashSet<>();
        kept.add(ownerId);
        for (UUID u : userIds == null ? List.<UUID>of() : userIds) {
            if (!active.contains(u)) throw new FreeGateException(FreeGateException.Code.UNKNOWN_USER);
            kept.add(u);
        }
        Integer limit = gateLimits(tenantId, g).users();
        if (limit != null && kept.size() > limit) throw new FreeGateException(FreeGateException.Code.TOO_MANY_USERS);
        jdbc.update("UPDATE billing_free_gates SET kept_user_ids = ?::uuid[], updated_at = now() WHERE tenant_id = ?",
            uuidArray(kept), tenantId);
        return new ArrayList<>(kept);
    }

    /** Step 2 on a paid plan with more than one location: the locations to keep (the main warehouse always). */
    public List<UUID> saveLocations(UUID tenantId, List<UUID> locationIds) {
        Gate g = lockOpen(tenantId);
        if (!canPickLocations(tenantId, g)) {
            throw new FreeGateException(FreeGateException.Code.LOCATIONS_NOT_PICKABLE);
        }
        UUID main = KeepPieceRules.mainLocation(jdbc, tenantId);
        if (main == null) throw new FreeGateException(FreeGateException.Code.NO_MAIN_WAREHOUSE);
        Set<UUID> live = new java.util.HashSet<>(jdbc.queryForList(
            "SELECT id FROM locations WHERE tenant_id = ? AND archived_at IS NULL", UUID.class, tenantId));
        Set<UUID> kept = new LinkedHashSet<>();
        kept.add(main);
        for (UUID l : locationIds == null ? List.<UUID>of() : locationIds) {
            if (!live.contains(l)) throw new FreeGateException(FreeGateException.Code.UNKNOWN_LOCATION);
            kept.add(l);
        }
        Integer limit = gateLimits(tenantId, g).locations();
        if (limit != null && kept.size() > limit) {
            throw new FreeGateException(FreeGateException.Code.TOO_MANY_LOCATIONS);
        }
        jdbc.update("UPDATE billing_free_gates SET kept_location_ids = ?::uuid[], updated_at = now() "
            + "WHERE tenant_id = ?", uuidArray(kept), tenantId);
        invalidate(tenantId);
        return new ArrayList<>(kept);
    }


    // ── managers / workers ──────────────────────────────────────────────────────

    /** "Remind the owner to pay" — once an hour per tenant at most; one email to the owners. */
    public Map<String, Object> remind(UUID tenantId, UUID userId) {
        Gate g = current(tenantId);
        if (g == null || !g.open() || !over(tenantId, gateLimits(tenantId, g))) {
            throw new FreeGateException(FreeGateException.Code.GATE_NOT_OPEN);
        }
        Instant now = clock.instant();
        int n = jdbc.update("UPDATE billing_free_gates SET last_reminded_at = ?, updated_at = now() "
            + "WHERE tenant_id = ? AND (last_reminded_at IS NULL OR last_reminded_at <= ?)",
            ts(now), tenantId, ts(now.minus(REMIND_EVERY)));
        if (n == 0) {
            throw new FreeGateException(FreeGateException.Code.REMIND_RATE_LIMITED);
        }
        String name = jdbc.query("SELECT name FROM users WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString(1) : null, userId, tenantId);
        ObjectNode p = JSON.createObjectNode();
        p.put("requested_by", name == null ? "" : name);
        p.put("hide_at", g.hideAt().toString());
        notices.queue(tenantId, "owner_reminder", "remind:" + (now.getEpochSecond() / 3600), mode(), p);
        log.info("free gate owner reminder tenant={}", tenantId);
        return Map.of("remindedAt", now.toString(), "nextAt", now.plus(REMIND_EVERY).toString());
    }

    // ── the job ─────────────────────────────────────────────────────────────────

    /**
     * One tenant, its own transaction work already open (caller): a confirmed gate past hide time claims its holds
     * in Shopify; an open gate past its default time applies the default (owner, main warehouse, oldest pieces) with
     * Shopify now. Returns what it did ("shopify", "default" or null).
     */
    public String runDue(UUID tenantId) {
        if (!settings.enabled()) return null;
        Gate g = current(tenantId);
        if (g == null) return null;
        Instant now = clock.instant();
        jdbc.queryForList("SELECT 1 FROM billing_free_gates WHERE tenant_id = ? FOR UPDATE", tenantId);
        g = load(tenantId);
        if (g.applied() && g.shopifyAppliedAt() == null && !now.isBefore(g.hideAt())) {
            int claimed = keep.claimGateHolds(tenantId);
            jdbc.update("UPDATE billing_free_gates SET shopify_applied_at = now(), updated_at = now() WHERE tenant_id = ?",
                tenantId);
            log.info("free gate hide time tenant={} pieces claimed={}", tenantId, claimed);
            return "shopify";
        }
        if (g.open() && !now.isBefore(g.defaultAt())) {
            Entitlements.Limits limits = gateLimits(tenantId, g);
            if (!over(tenantId, limits)) return null;
            long pieceLimit = limits.pieces() == null ? Long.MAX_VALUE : limits.pieces();
            KeepPieceRules.Plan plan = KeepPieceRules.defaultPlan(jdbc, tenantId, pieceLimit);
            UUID owner = firstOwner(tenantId);
            Set<UUID> keptLocations = KeepPieceRules.keptLocations(jdbc, tenantId, plan.locationId());
            Set<String> aside = new LinkedHashSet<>(plan.aside());
            aside.addAll(KeepPieceRules.availableElsewhere(jdbc, tenantId, keptLocations));
            PlanKeep.GateOutcome o = keep.applyGate(tenantId, keyPrefix(g) + g.freeSince().getEpochSecond()
                + ":default", owner, keptUsers(tenantId, g, owner), keptLocations, aside, true, g.planCode());
            jdbc.update("""
                    UPDATE billing_free_gates SET state = 'defaulted', kept_location_id = ?, shopify_applied_at = now(),
                           updated_at = now() WHERE tenant_id = ? AND state = 'open'
                    """, plan.locationId(), tenantId);
            invalidate(tenantId);
            log.info("free gate default applied tenant={} held={} signed_out={} archived={}", tenantId, o.held(),
                o.deactivated(), o.archived());
            return "default";
        }
        return null;
    }

    /** Tenants the job looks at (owner pool reads ids only — the job's caller passes them in). */
    public static final String DUE_TENANTS_SQL =
        "SELECT tenant_id FROM billing_free_gates WHERE state = 'open' "
        + "OR (state IN ('confirmed', 'defaulted') AND shopify_applied_at IS NULL)";

    private String mode() {
        KashierProvider k = kashier == null ? null : kashier.getIfAvailable();
        if (k == null || !k.available()) return "live";
        return k.config().mode().name().toLowerCase(Locale.ROOT);
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    private static Instant inst(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
