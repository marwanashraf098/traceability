package com.traceability.billing.entitlements;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.BillingRollout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6b — THE effective plan of a tenant: its limits ({pieces, users, locations}, null = unlimited) and features
 * ({analytics, bazar_pos, returns_portal}). The ONE server-side answer; nothing else reads {@code billing_plans.limits}
 * / {@code features} (PlanLimitGuardTest source scan). Rules, in order (approved 2026-12-03):
 * <ol>
 *   <li>not {@link BillingRollout#includedTenant} (demo, review / simulated courier, row not visible) → unlimited
 *       ({@code exempt});</li>
 *   <li>{@link BillingRollout#on} false for the tenant → unlimited ({@code billing_off});</li>
 *   <li>subscription {@code active} / {@code past_due} → that subscription's own (plan_code, interval, plan_version)
 *       row ({@code subscription}) — limits follow the version, like the price;</li>
 *   <li>{@code trialing} AND the database's now() before {@code trial_ends_at} → the latest active {@code max}
 *       ({@code trial}) — a trial past its end is Free at once, even before the trial-end job moved the row (Kashier
 *       S8; the same clock as BillingSubscriptionWriter.endTrial's guard);</li>
 *   <li>NO subscription row AND now before {@link BillingLaunch#paidStartDeadline} (03:00 Cairo the day after the
 *       paid start date — the whole paid start day is left to subscribe, approved 2026-12-09) → unlimited
 *       ({@code before_paid_start}) — the legacy promise only (S8 decision 2): since S8 every new tenant has a row
 *       from signup (trialing, or Free when its shop already had a trial), so a row never gets it;</li>
 *   <li>otherwise (state {@code free}, a trial past its end, or no row after the date) → the latest active
 *       {@code free} ({@code free}).</li>
 * </ol>
 * Runs in the caller's transaction and tenant context (RLS), inside a NESTED transaction (a savepoint) so that any
 * error fails OPEN ({@code error}, unlimited, WARN) without spoiling the caller's transaction.
 */
@Component
public class Entitlements {

    private static final Logger log = LoggerFactory.getLogger(Entitlements.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String SOURCE_EXEMPT = "exempt";
    public static final String SOURCE_BILLING_OFF = "billing_off";
    public static final String SOURCE_SUBSCRIPTION = "subscription";
    public static final String SOURCE_TRIAL = "trial";
    public static final String SOURCE_BEFORE_PAID_START = "before_paid_start";
    public static final String SOURCE_FREE = "free";
    public static final String SOURCE_ERROR = "error";

    /** A plan's limits; null = unlimited. */
    public record Limits(Integer pieces, Integer users, Integer locations) {
        public static final Limits UNLIMITED = new Limits(null, null, null);

        public Integer of(String dimension) {
            return switch (dimension) {
                case PlanUsage.PIECES -> pieces;
                case PlanUsage.USERS -> users;
                case PlanUsage.LOCATIONS -> locations;
                default -> throw new IllegalArgumentException("unknown dimension");
            };
        }

        public boolean any() {
            return pieces != null || users != null || locations != null;
        }
    }

    /** A plan's features. */
    public record Features(boolean analytics, boolean bazarPos, boolean returnsPortal) {
        public static final Features ALL = new Features(true, true, true);

        public boolean has(String feature) {
            return switch (feature) {
                case FEATURE_ANALYTICS -> analytics;
                case FEATURE_BAZAR_POS -> bazarPos;
                case FEATURE_RETURNS_PORTAL -> returnsPortal;
                default -> throw new IllegalArgumentException("unknown feature");
            };
        }
    }

    public static final String FEATURE_ANALYTICS = "analytics";
    public static final String FEATURE_BAZAR_POS = "bazar_pos";
    public static final String FEATURE_RETURNS_PORTAL = "returns_portal";

    /** The answer: {@code planCode} null when unlimited by rule (exempt / billing off / before paid start / error). */
    public record Effective(String planCode, String source, Limits limits, Features features) {
        static Effective unlimited(String source) {
            return new Effective(null, source, Limits.UNLIMITED, Features.ALL);
        }

        /** Free while billing applies (rule 6): the restricted state is "this AND over a limit". */
        public boolean free() {
            return SOURCE_FREE.equals(source);
        }
    }

    private final JdbcTemplate jdbc;
    private final BillingRollout rollout;
    private final TransactionTemplate nested;
    private Clock clock = Clock.systemUTC();

    public Entitlements(JdbcTemplate jdbc, BillingRollout rollout, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.rollout = rollout;
        this.nested = new TransactionTemplate(txm);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /** The tenant's effective plan (caller's transaction + tenant context). Never throws: an error is unlimited. */
    public Effective effective(UUID tenantId) {
        try {
            Effective e = nested.execute(s -> compute(tenantId));
            return e == null ? Effective.unlimited(SOURCE_ERROR) : e;
        } catch (RuntimeException e) {
            log.warn("entitlements: effective plan unreadable, failing open tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
            return Effective.unlimited(SOURCE_ERROR);
        }
    }

    /**
     * Kashier S7b — the limits a tenant WILL have on a given plan (the keep step's picker shows them before the
     * boundary): the same exemptions as {@link #effective} (not included / billing off → unlimited; Free before the paid
     * start date → unlimited, only for a tenant with no subscription row — S8), then that plan's row — {@code version} null = its latest active version. Never throws.
     */
    public Effective forPlan(UUID tenantId, String code, String interval, Integer version) {
        try {
            Effective e = nested.execute(s -> {
                if (!BillingRollout.includedTenant(jdbc, tenantId)) return Effective.unlimited(SOURCE_EXEMPT);
                if (!rollout.on(tenantId)) return Effective.unlimited(SOURCE_BILLING_OFF);
                if ("free".equals(code) && !hasSubscription(tenantId)) {   // S8: the legacy promise only
                    java.time.Instant deadline = BillingLaunch.paidStartDeadline(jdbc, tenantId);
                    if (deadline == null) return Effective.unlimited(SOURCE_ERROR);
                    if (clock.instant().isBefore(deadline)) return Effective.unlimited(SOURCE_BEFORE_PAID_START);
                }
                String source = "free".equals(code) ? SOURCE_FREE : SOURCE_SUBSCRIPTION;
                if (version == null) {
                    return plan(source, """
                            SELECT code, limits::text AS limits, features::text AS features FROM billing_plans
                             WHERE code = ? AND interval = ? AND active ORDER BY version DESC LIMIT 1
                            """, code, interval == null ? "month" : interval);
                }
                return plan(source, """
                        SELECT code, limits::text AS limits, features::text AS features FROM billing_plans
                         WHERE code = ? AND interval = ? AND version = ?
                        """, code, interval, version);
            });
            return e == null ? Effective.unlimited(SOURCE_ERROR) : e;
        } catch (RuntimeException e) {
            log.warn("entitlements: plan unreadable, failing open tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
            return Effective.unlimited(SOURCE_ERROR);
        }
    }

    private Effective compute(UUID tenantId) {
        if (!BillingRollout.includedTenant(jdbc, tenantId)) return Effective.unlimited(SOURCE_EXEMPT);
        if (!rollout.on(tenantId)) return Effective.unlimited(SOURCE_BILLING_OFF);
        List<Map<String, Object>> subs = jdbc.queryForList(
            "SELECT state, plan_code, interval, plan_version, (trial_ends_at > now()) AS trial_running "
            + "FROM billing_subscriptions WHERE tenant_id = ?", tenantId);
        String state = subs.isEmpty() ? null : (String) subs.get(0).get("state");
        if ("active".equals(state) || "past_due".equals(state)) {
            Map<String, Object> s = subs.get(0);
            return plan(SOURCE_SUBSCRIPTION, """
                    SELECT code, limits::text AS limits, features::text AS features FROM billing_plans
                     WHERE code = ? AND interval = ? AND version = ?
                    """, s.get("plan_code"), s.get("interval"), s.get("plan_version"));
        }
        if ("trialing".equals(state) && Boolean.TRUE.equals(subs.get(0).get("trial_running"))) {
            return plan(SOURCE_TRIAL, """
                    SELECT code, limits::text AS limits, features::text AS features FROM billing_plans
                     WHERE code = 'max' AND active ORDER BY version DESC, interval LIMIT 1
                    """);
        }
        if (!subs.isEmpty()) return freePlan();   // S8: a row never gets the before-paid-start promise
        java.time.Instant deadline = BillingLaunch.paidStartDeadline(jdbc, tenantId);
        if (deadline == null) return Effective.unlimited(SOURCE_ERROR);
        if (clock.instant().isBefore(deadline)) return Effective.unlimited(SOURCE_BEFORE_PAID_START);
        return plan(SOURCE_FREE, """
                SELECT code, limits::text AS limits, features::text AS features FROM billing_plans
                 WHERE code = 'free' AND active ORDER BY version DESC, interval LIMIT 1
                """);
    }

    private Effective freePlan() {
        return plan(SOURCE_FREE, """
                SELECT code, limits::text AS limits, features::text AS features FROM billing_plans
                 WHERE code = 'free' AND active ORDER BY version DESC, interval LIMIT 1
                """);
    }

    private boolean hasSubscription(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ?", Integer.class,
            tenantId);
        return n != null && n > 0;
    }

    private Effective plan(String source, String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        if (rows.isEmpty()) {
            log.warn("entitlements: no plan row for source={} — failing open", source);
            return Effective.unlimited(SOURCE_ERROR);
        }
        Map<String, Object> r = rows.get(0);
        try {
            JsonNode l = JSON.readTree((String) r.get("limits"));
            JsonNode f = JSON.readTree((String) r.get("features"));
            return new Effective((String) r.get("code"), source,
                new Limits(intOrNull(l, "pieces"), intOrNull(l, "users"), intOrNull(l, "locations")),
                new Features(f.path("analytics").asBoolean(true), f.path("bazar_pos").asBoolean(true),
                    f.path("returns_portal").asBoolean(true)));
        } catch (Exception e) {
            log.warn("entitlements: plan row unreadable source={} error={} — failing open", source,
                e.getClass().getSimpleName());
            return Effective.unlimited(SOURCE_ERROR);
        }
    }

    private static Integer intOrNull(JsonNode n, String key) {
        JsonNode v = n.path(key);
        return v.isNumber() ? v.intValue() : null;
    }

    /**
     * The plan catalog Settings › Billing shows (latest active version per code + interval): code, interval,
     * amount_minor, limits / features as JSON text. Display only — the one other reader of the two columns, kept here
     * so they are read in one class.
     */
    public static List<Map<String, Object>> catalog(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT DISTINCT ON (code, interval) code, interval, amount_minor, limits::text AS limits,
                       features::text AS features
                  FROM billing_plans WHERE active
                 ORDER BY code, interval, version DESC
                """);
    }
}
