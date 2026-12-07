package com.traceability.admin.platform;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3b — the Health page's tile levels and the founder alert rules. Pure: platform aggregates (hatch #19)
 * and per-tenant facts in, levels / firings out. Thresholds: {@link HealthThresholds}.
 *
 * <p>Rules (rule_key — scope — fires when):
 * <ul>
 *   <li>{@code webhook_stall} — tenant — oldest unprocessed Shopify webhook older than 5 min;</li>
 *   <li>{@code job_heartbeat_stale} — platform — newest JobRunr heartbeat older than 2 min, or no server;</li>
 *   <li>{@code failed_jobs} — platform — more than 10 FAILED jobs in the last 15 min;</li>
 *   <li>{@code connections_high} — platform — client connections above 80 % of max_connections;</li>
 *   <li>{@code disconnected_store_webhooks} — tenant — a disconnected store still receiving webhooks;</li>
 *   <li>{@code bosta_poll_stale} — tenant — Bosta status poll older than 30 min for a tenant that needs polling.</li>
 *   <li>{@code snapshot_stale} — platform — (A3p) a tenant's background snapshot row is missing or older than its
 *       tier allows ({@code admin.snapshot.SnapshotTiers#overdue}): the tenant rules above would be running on old
 *       data, so the founders are told instead of being quietly given old numbers. A tenant's facts are used for the
 *       tenant rules only while its row is at most 10 minutes old — an older row makes that tenant unknown.</li>
 * </ul>
 * A part that couldn't be read (null) never fires and never resolves: its rules are reported in {@link
 * Evaluation#unknownPlatformRules} / the tenant is in {@link Evaluation#unknownTenants}.
 */
public final class HealthRules {

    private HealthRules() {}

    public enum Level { GREEN, AMBER, RED, GREY;
        public String wire() { return name().toLowerCase(); }
    }

    public static final List<String> PLATFORM_RULES = List.of("job_heartbeat_stale", "failed_jobs", "connections_high",
            "snapshot_stale");
    public static final List<String> TENANT_RULES = List.of("webhook_stall", "disconnected_store_webhooks", "bosta_poll_stale");

    public record TenantInput(UUID tenantId, String name, TenantHealthFacts.Facts facts) {}

    public record Firing(String ruleKey, UUID tenantId, String tenantName, String summary, Map<String, Object> numbers) {}

    /**
     * {@code unknownKeys} (A5a): single (rule, tenant) pairs that are unknown this run ("rule|tenantId", tenant null =
     * the zero UUID) — the billing rules use it so that a tenant whose billing facts are stale keeps only its BILLING
     * alerts unresolved, never its other ones.
     */
    public record Evaluation(List<Firing> firings, List<String> unknownPlatformRules, List<UUID> unknownTenants,
                             java.util.Set<String> unknownKeys) {
        public Evaluation(List<Firing> firings, List<String> unknownPlatformRules, List<UUID> unknownTenants) {
            this(firings, unknownPlatformRules, unknownTenants, java.util.Set.of());
        }

        /** Both evaluations' firings and unknowns (the A3 rules + the A5a billing rules, one alert run). */
        public Evaluation plus(Evaluation other) {
            List<Firing> f = new ArrayList<>(firings);
            f.addAll(other.firings());
            List<String> up = new ArrayList<>(unknownPlatformRules);
            up.addAll(other.unknownPlatformRules());
            List<UUID> ut = new ArrayList<>(unknownTenants);
            ut.addAll(other.unknownTenants());
            java.util.Set<String> uk = new java.util.LinkedHashSet<>(unknownKeys);
            uk.addAll(other.unknownKeys());
            return new Evaluation(f, up, ut, uk);
        }
    }

    /**
     * The background snapshot's state for {@code snapshot_stale}: {@code known} false right after startup (the job
     * hasn't run yet — neither fire nor resolve); {@code overdue} tenants whose row is missing or too old.
     */
    public record SnapshotState(boolean known, int overdue, Long oldestRowMinutes) {}

    // ── platform readings ────────────────────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    static Map<String, Object> jobrunr(Map<String, Object> platform) {
        Object j = platform == null ? null : platform.get("jobrunr");
        return j instanceof Map ? (Map<String, Object>) j : null;
    }

    static Long num(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Number n ? n.longValue() : null;
    }

    @SuppressWarnings("unchecked")
    public static Long connections(Map<String, Object> platform) {
        Object c = platform == null ? null : platform.get("connections_by_state");
        if (!(c instanceof Map)) return null;
        long sum = 0;
        for (Object v : ((Map<String, Object>) c).values()) if (v instanceof Number n) sum += n.longValue();
        return sum;
    }

    public static Integer connectionsPct(Map<String, Object> platform) {
        Long used = connections(platform), max = num(platform, "max_connections");
        if (used == null || max == null || max == 0) return null;
        return (int) Math.round(used * 100.0 / max);
    }

    static long secondsSince(Instant at, Instant now) {
        return Duration.between(at, now).getSeconds();
    }

    // ── tiles ────────────────────────────────────────────────────────────────────────────────────────────────────

    public static Level shopifyLevel(List<TenantInput> tenants, Instant now) {
        Level l = Level.GREEN;
        for (TenantInput t : tenants) {
            if (t.facts() == null) continue;
            Instant o = t.facts().oldestUnprocessedAt();
            if (o != null && secondsSince(o, now) > HealthThresholds.ALERT_WEBHOOK_STALL.getSeconds()) return Level.RED;
            if (o != null && secondsSince(o, now) > HealthThresholds.WATCH_WEBHOOK_STALL.getSeconds()) l = Level.AMBER;
            if (t.facts().failed1h() > 0) l = Level.AMBER;
            for (var s : t.facts().disconnectedStores()) if (s.webhooksLastHour() > 0) l = Level.AMBER;
        }
        return l;
    }

    public static Level bostaLevel(List<TenantInput> tenants, Instant now) {
        Level l = Level.GREEN;
        for (TenantInput t : tenants) {
            var f = t.facts();
            if (f == null) continue;
            if (f.bostaPollNeeded()) {
                Instant p = f.bostaLastPolledAt();
                long age = p == null ? Long.MAX_VALUE : secondsSince(p, now);
                if (age > HealthThresholds.ALERT_BOSTA_POLL_STALE.getSeconds()) return Level.RED;
                if (age > HealthThresholds.WATCH_BOSTA_POLL_STALE.getSeconds()) l = Level.AMBER;
            }
            if (f.bostaErrors1h() > 0 || f.bostaKeyRejected()) l = Level.AMBER;
        }
        return l;
    }

    public static Level jobsLevel(Map<String, Object> platform) {
        Map<String, Object> j = jobrunr(platform);
        if (j == null) return Level.GREY;
        Long servers = num(j, "servers"), hb = num(j, "newest_heartbeat_age_seconds"), f15 = num(j, "failed_last_15m"),
                f1h = num(j, "failed_last_1h");
        if (servers != null && servers == 0) return Level.RED;
        if (hb != null && hb > HealthThresholds.ALERT_HEARTBEAT_STALE.getSeconds()) return Level.RED;
        if (f15 != null && f15 > HealthThresholds.ALERT_FAILED_JOBS_15M) return Level.RED;
        if (f1h != null && f1h > 0) return Level.AMBER;
        return Level.GREEN;
    }

    public static Level databaseLevel(Map<String, Object> platform) {
        if (platform == null) return Level.GREY;
        Integer pct = connectionsPct(platform);
        Long idle = num(platform, "oldest_idle_in_transaction_seconds"), longest = num(platform, "longest_active_query_seconds");
        if (pct != null && pct > HealthThresholds.ALERT_CONNECTIONS_PCT) return Level.RED;
        if (idle != null && idle > HealthThresholds.ALERT_IDLE_IN_TX.getSeconds()) return Level.RED;
        if ((pct != null && pct > HealthThresholds.WATCH_CONNECTIONS_PCT)
                || (idle != null && idle > HealthThresholds.WATCH_IDLE_IN_TX.getSeconds())
                || (longest != null && longest > HealthThresholds.WATCH_LONGEST_QUERY.getSeconds())) return Level.AMBER;
        return Level.GREEN;
    }

    // ── alerts ───────────────────────────────────────────────────────────────────────────────────────────────────

    public static Evaluation evaluate(Map<String, Object> platform, List<TenantInput> tenants, Instant now) {
        return evaluate(platform, tenants, null, now);
    }

    /** As above, plus {@code snapshot_stale} from {@code snapshot} (null = not evaluated at all). */
    public static Evaluation evaluate(Map<String, Object> platform, List<TenantInput> tenants, SnapshotState snapshot,
                                      Instant now) {
        List<Firing> out = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        List<UUID> unknownTenants = new ArrayList<>();

        if (snapshot != null) {
            if (!snapshot.known()) {
                unknown.add("snapshot_stale");
            } else if (snapshot.overdue() > 0) {
                out.add(new Firing("snapshot_stale", null, null, "The merchant snapshot is stale",
                        numbers("merchants_overdue", (long) snapshot.overdue(),
                                "oldest_row_minutes", snapshot.oldestRowMinutes(),
                                "threshold_minutes", ALERT_SNAPSHOT_MAX_AGE_MINUTES)));
            }
        }

        Map<String, Object> j = jobrunr(platform);
        if (j == null) {
            unknown.add("job_heartbeat_stale");
            unknown.add("failed_jobs");
        } else {
            Long servers = num(j, "servers"), hb = num(j, "newest_heartbeat_age_seconds");
            if ((servers != null && servers == 0) || (hb != null && hb > HealthThresholds.ALERT_HEARTBEAT_STALE.getSeconds())) {
                out.add(new Firing("job_heartbeat_stale", null, null,
                        "Background job server heartbeat is stale",
                        numbers("servers", servers, "heartbeat_age_seconds", hb,
                                "threshold_seconds", HealthThresholds.ALERT_HEARTBEAT_STALE.getSeconds())));
            }
            Long f15 = num(j, "failed_last_15m");
            if (f15 != null && f15 > HealthThresholds.ALERT_FAILED_JOBS_15M) {
                out.add(new Firing("failed_jobs", null, null, "Many background jobs failed",
                        numbers("failed_last_15m", f15, "threshold", HealthThresholds.ALERT_FAILED_JOBS_15M)));
            }
        }
        Integer pct = connectionsPct(platform);
        if (pct == null) {
            unknown.add("connections_high");
        } else if (pct > HealthThresholds.ALERT_CONNECTIONS_PCT) {
            out.add(new Firing("connections_high", null, null, "Database connections are high",
                    numbers("connections", connections(platform), "max_connections", num(platform, "max_connections"),
                            "percent", pct, "threshold_percent", HealthThresholds.ALERT_CONNECTIONS_PCT)));
        }

        for (TenantInput t : tenants) {
            var f = t.facts();
            if (f == null) {
                unknownTenants.add(t.tenantId());
                continue;
            }
            Instant o = f.oldestUnprocessedAt();
            if (o != null && secondsSince(o, now) > HealthThresholds.ALERT_WEBHOOK_STALL.getSeconds()) {
                out.add(new Firing("webhook_stall", t.tenantId(), t.name(), "Shopify webhooks are stalled",
                        numbers("oldest_unprocessed_minutes", secondsSince(o, now) / 60,
                                "received_last_15m", f.received15m(), "processed_last_15m", f.processed15m(),
                                "threshold_minutes", HealthThresholds.ALERT_WEBHOOK_STALL.toMinutes())));
            }
            long still = f.disconnectedStores().stream().mapToLong(TenantHealthFacts.DisconnectedStore::webhooksLastHour).sum();
            if (still >= HealthThresholds.ALERT_DISCONNECTED_WEBHOOKS_1H) {
                out.add(new Firing("disconnected_store_webhooks", t.tenantId(), t.name(),
                        "A disconnected Shopify store is still receiving webhooks",
                        numbers("webhooks_last_hour", still, "disconnected_stores", (long) f.disconnectedStores().size())));
            }
            if (f.bostaPollNeeded()) {
                Instant p = f.bostaLastPolledAt();
                Long age = p == null ? null : secondsSince(p, now) / 60;
                if (age == null || age > HealthThresholds.ALERT_BOSTA_POLL_STALE.toMinutes()) {
                    out.add(new Firing("bosta_poll_stale", t.tenantId(), t.name(), "Bosta polling is stale",
                            numbers("minutes_since_last_poll", age,
                                    "threshold_minutes", HealthThresholds.ALERT_BOSTA_POLL_STALE.toMinutes())));
                }
            }
        }
        return new Evaluation(out, unknown, unknownTenants);
    }

    /** Shown with snapshot_stale: an ACTIVE tenant's row may be at most this old (SnapshotTiers.ALERT_MAX_AGE). */
    static final long ALERT_SNAPSHOT_MAX_AGE_MINUTES = 10;

    static Map<String, Object> numbers(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
