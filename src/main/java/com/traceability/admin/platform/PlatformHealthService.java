package com.traceability.admin.platform;

import com.traceability.admin.billing.AdminBillingSettings;
import com.traceability.admin.billing.BillingHealthRules;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.merchants.AdminTenantFlags;
import com.traceability.admin.platform.AdminTenantLoop.Tenant;
import com.traceability.admin.platform.HealthRules.Level;
import com.traceability.admin.platform.HealthRules.TenantInput;
import com.traceability.admin.snapshot.SnapshotTiers;
import com.traceability.admin.snapshot.TenantDirectory;
import com.traceability.admin.snapshot.TenantSnapshots;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A3b — the Health page and the founder alerts' input. Platform aggregates come from hatch #19
 * ({@code admin_platform_health()}, admin pool) — cached {@link #PLATFORM_TTL} for the page, read fresh by the alert
 * job. Since A3p each tenant's integration health ({@link TenantHealthFacts}) comes from the background snapshot
 * ({@link TenantSnapshots}, one SELECT; a tenant with no row is "computing", one whose read failed "unavailable").
 * Tenants flagged ignore_in_health are listed separately (the snapshot never reads their health). The alert job uses a
 * tenant's facts only while its row is at most 10 minutes old ({@link SnapshotTiers#freshForAlerts}) — an older row
 * makes the tenant unknown — and carries the snapshot's staleness for the {@code snapshot_stale} rule.
 */
@Service
public class PlatformHealthService {

    private static final Logger log = LoggerFactory.getLogger(PlatformHealthService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Hatch #19's result is cached this long for the page (A3p). */
    public static final Duration PLATFORM_TTL = Duration.ofSeconds(30);

    private final AdminDb db;
    private final AdminTenantLoop loop;
    private final AdminTenantFlags flags;
    private final AdminAudit audit;
    private final TenantSnapshots snapshots;
    private final TenantDirectory directory;
    private final AdminBillingSettings billingSettings;
    private final TtlCache<Map<String, Object>> platformCache = new TtlCache<>(PLATFORM_TTL, Clock.systemUTC());

    public PlatformHealthService(AdminDb db, AdminTenantLoop loop, AdminTenantFlags flags, AdminAudit audit,
                                 TenantSnapshots snapshots, TenantDirectory directory,
                                 AdminBillingSettings billingSettings,
                                 @Value("${traced.admin.alerts.enabled:false}") boolean alertsEnabled) {
        this.alertsEnabled = alertsEnabled;
        this.db = db;
        this.loop = loop;
        this.flags = flags;
        this.audit = audit;
        this.snapshots = snapshots;
        this.directory = directory;
        this.billingSettings = billingSettings;
    }

    /**
     * {@code at}: the newest snapshot row behind {@code tenants}; {@code computedAt}: per tenant (absent = no row yet,
     * "computing"); {@code snapshotState}: for the {@code snapshot_stale} rule.
     */
    /**
     * {@code billing} (A5a): the billing alert inputs — watched tenants NOT flagged Test account (their billing never
     * pages anyone); {@code billingQuiet}: the test-flagged ones (their open billing alerts resolve without a notice).
     */
    public record Snapshot(Instant at, Map<String, Object> platform, List<TenantInput> tenants, List<Tenant> ignored,
                           Map<UUID, Instant> computedAt, HealthRules.SnapshotState snapshotState,
                           List<BillingHealthRules.Input> billing, Set<UUID> billingQuiet) {
        public Snapshot(Instant at, Map<String, Object> platform, List<TenantInput> tenants, List<Tenant> ignored) {
            this(at, platform, tenants, ignored, Map.of(), null, List.of(), Set.of());
        }

        public Snapshot(Instant at, Map<String, Object> platform, List<TenantInput> tenants, List<Tenant> ignored,
                        Map<UUID, Instant> computedAt, HealthRules.SnapshotState snapshotState) {
            this(at, platform, tenants, ignored, computedAt, snapshotState, List.of(), Set.of());
        }
    }

    public AdminBillingSettings billingSettings() {
        return billingSettings;
    }

    /** The hatch's jsonb as a map; null when it can't be read (the page then shows grey tiles). */
    Map<String, Object> platform() {
        try {
            String json = AdminTimings.time("health.platform_hatch",
                    () -> db.jdbc().queryForObject("SELECT admin_platform_health()::text", String.class));
            return json == null ? null : JSON.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("admin platform health unreadable ({})", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * @param forAlerts true: the hatch is read fresh, a tenant's facts are used only while its row is fresh enough for
     *                  alerts, and the snapshot's staleness is computed; false: the page (cached hatch, any row).
     */
    Snapshot load(boolean forAlerts) {
        Map<String, Object> platform;
        if (forAlerts) {
            platform = platform();
            if (platform != null) {
                Map<String, Object> fresh = platform;
                platformCache.invalidate();
                platformCache.get(() -> fresh);
            }
        } else {
            platform = platformCache.get(this::platform);
        }
        Instant now = Instant.now();
        Map<UUID, AdminTenantFlags.Flags> f = flags.all();
        List<Tenant> all = loop.tenants();
        List<Tenant> watched = new ArrayList<>(), ignored = new ArrayList<>();
        for (Tenant t : all) {
            AdminTenantFlags.Flags fl = f.get(t.id());
            if (fl != null && fl.ignoreInHealth()) ignored.add(t);
            else watched.add(t);
        }
        Map<UUID, TenantSnapshots.Row> rows = AdminTimings.time("health.snapshot", snapshots::all);
        List<TenantInput> inputs = new ArrayList<>();
        List<BillingHealthRules.Input> billing = new ArrayList<>();
        Set<UUID> billingQuiet = new java.util.HashSet<>();
        Map<UUID, Instant> computedAt = new HashMap<>();
        Instant newest = null;
        for (Tenant t : watched) {
            TenantSnapshots.Row r = rows.get(t.id());
            AdminTenantFlags.Flags fl = f.get(t.id());
            if (fl != null && fl.isTest()) {
                billingQuiet.add(t.id());
            } else {
                boolean usable = r != null && r.billing() != null
                        && (!forAlerts || SnapshotTiers.freshForAlerts(r.billingAt(), now));
                billing.add(new BillingHealthRules.Input(t.id(), t.name(), usable ? r.billing() : null));
            }
            TenantHealthFacts.Facts h = null;
            if (r != null && r.computedAt() != null) {
                computedAt.put(t.id(), r.computedAt());
                if (newest == null || r.computedAt().isAfter(newest)) newest = r.computedAt();
                if (!forAlerts || SnapshotTiers.freshForAlerts(r.computedAt(), now)) h = r.health();
            }
            inputs.add(new TenantInput(t.id(), t.name(), h));
        }
        HealthRules.SnapshotState state = null;
        if (forAlerts) {
            TenantSnapshots.Staleness st = snapshots.staleness(rows, watched, now);
            state = new HealthRules.SnapshotState(st.known(), st.overdue(), st.oldestRowMinutes());
        }
        return new Snapshot(newest == null ? now : newest, platform, inputs, ignored, computedAt, state, billing,
                billingQuiet);
    }

    public Snapshot snapshot() {
        return load(false);
    }

    /** For the alert job: hatch #19 read fresh (and re-primes the page's 30 s cache), the snapshot's fresh rows only. */
    public Snapshot fresh() {
        return load(true);
    }

    // ── the page ─────────────────────────────────────────────────────────────────────────────────────────────────

    public Map<String, Object> page(AdminPrincipal p, Client client) {
        long t0 = System.nanoTime();
        try {
            return pageTimed(p, client);
        } finally {
            log.info("admin endpoint timing view=health ms={}", AdminTimings.ms(t0));
        }
    }

    private Map<String, Object> pageTimed(AdminPrincipal p, Client client) {
        Snapshot s = snapshot();
        Instant now = Instant.now();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", s.at().toString());
        out.put("platform", s.platform());
        List<Map<String, Object>> tiles = new ArrayList<>(tiles(s, now));
        Map<String, Object> billing = billingSection(s, now);
        tiles.add(billingTile(s, now));
        out.put("tiles", tiles);
        out.put("billing", billing);
        List<Map<String, Object>> rows = new ArrayList<>();
        int unavailable = 0;
        for (TenantInput t : s.tenants()) {
            Instant at = s.computedAt().get(t.tenantId());
            Map<String, Object> r = tenantRow(t, now, at, storeId -> directory.shopDomain(t.tenantId(), storeId));
            if (t.facts() == null && at != null) unavailable++;
            rows.add(r);
        }
        rows.sort((a, b) -> Integer.compare(rank((String) b.get("level")), rank((String) a.get("level"))));
        out.put("tenants", rows);
        List<Map<String, Object>> ign = new ArrayList<>();
        for (Tenant t : s.ignored()) ign.add(Map.of("tenantId", t.id().toString(), "name", t.name()));
        out.put("ignored", ign);
        out.put("alerts", alerts());
        out.put("alertsEnabled", alertsEnabled);

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("view", "health");
        d.put("tenants", rows.size());
        d.put("unavailable", unavailable);
        d.put("ignored", ign.size());
        audit.record(p.adminUserId(), "health_view", client.ip(), client.userAgent(), d);
        return out;
    }

    private final boolean alertsEnabled;

    /** A5a — the Billing tile: level from {@link BillingHealthRules#level}, the platform's 24 h / 7 d numbers. */
    Map<String, Object> billingTile(Snapshot s, Instant now) {
        HealthRules.Evaluation ev = BillingHealthRules.evaluate(s.billing(), billingSettings, now);
        long failed7d = 0, webhooks = 0, problems = 0;
        for (BillingHealthRules.Input t : s.billing()) {
            if (t.core() == null) continue;
            failed7d += t.core().failed7d();
            webhooks += t.core().webhooks24h();
            problems += t.core().webhookProblems24h();
        }
        return tile("billing", "Billing (Kashier " + billingSettings.runningMode() + ")",
                BillingHealthRules.level(ev, s.billing()),
                webhooks + " webhook(s) in 24 h · " + problems + " failed read-back",
                failed7d + " failed charge(s) in 7 days · " + ev.firings().size() + " billing alert(s)");
    }

    /**
     * A5a — the Health page's Billing section: what the billing rules see now (on the page's snapshot, whatever its
     * age), each rule with its firings, and billing's switches. Counts, names and codes only.
     */
    Map<String, Object> billingSection(Snapshot s, Instant now) {
        HealthRules.Evaluation ev = BillingHealthRules.evaluate(s.billing(), billingSettings, now);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("switches", billingSettings.describe());
        out.put("info", BillingHealthRules.info(billingSettings));
        out.put("level", BillingHealthRules.level(ev, s.billing()).wire());
        long known = s.billing().stream().filter(t -> t.core() != null).count();
        out.put("merchants", s.billing().size());
        out.put("withFacts", known);
        out.put("testFlagged", s.billingQuiet().size());
        List<Map<String, Object>> rules = new ArrayList<>();
        List<String> order = new ArrayList<>(BillingHealthRules.PLATFORM_RULES);
        order.addAll(BillingHealthRules.TENANT_RULES);
        for (String rule : order) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("rule", rule);
            r.put("title", BillingHealthRules.TITLES.get(rule));
            List<Map<String, Object>> fs = new ArrayList<>();
            for (HealthRules.Firing f : ev.firings()) {
                if (!f.ruleKey().equals(rule)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                if (f.tenantId() != null) {
                    m.put("tenantId", f.tenantId().toString());
                    m.put("tenantName", f.tenantName());
                }
                m.put("numbers", f.numbers());
                fs.add(m);
            }
            r.put("firing", fs);
            rules.add(r);
        }
        out.put("rules", rules);
        return out;
    }

    private static int rank(String level) {
        return switch (level) { case "red" -> 3; case "amber" -> 2; case "grey" -> 1; default -> 0; };
    }

    static List<Map<String, Object>> tiles(Snapshot s, Instant now) {
        List<Map<String, Object>> t = new ArrayList<>();
        long stalled = s.tenants().stream().filter(x -> x.facts() != null && x.facts().oldestUnprocessedAt() != null
                && HealthRules.secondsSince(x.facts().oldestUnprocessedAt(), now)
                   > HealthThresholds.ALERT_WEBHOOK_STALL.getSeconds()).count();
        long rx = s.tenants().stream().filter(x -> x.facts() != null).mapToLong(x -> x.facts().received1h()).sum();
        long px = s.tenants().stream().filter(x -> x.facts() != null).mapToLong(x -> x.facts().processed1h()).sum();
        t.add(tile("shopify", "Shopify webhooks", HealthRules.shopifyLevel(s.tenants(), now),
                px + " of " + rx + " processed in the last hour", stalled + " merchant(s) stalled > 5 min"));

        long stale = s.tenants().stream().filter(x -> x.facts() != null && x.facts().bostaPollNeeded()
                && (x.facts().bostaLastPolledAt() == null || HealthRules.secondsSince(x.facts().bostaLastPolledAt(), now)
                    > HealthThresholds.ALERT_BOSTA_POLL_STALE.getSeconds())).count();
        long errs = s.tenants().stream().filter(x -> x.facts() != null).mapToLong(x -> x.facts().bostaErrors1h()).sum();
        long keys = s.tenants().stream().filter(x -> x.facts() != null && x.facts().bostaKeyRejected()).count();
        t.add(tile("bosta", "Bosta webhooks + polling", HealthRules.bostaLevel(s.tenants(), now),
                errs + " error(s) in the last hour (known noise left out)",
                stale + " merchant(s) polled > 30 min ago · " + keys + " key(s) rejected"));

        Map<String, Object> j = HealthRules.jobrunr(s.platform());
        t.add(tile("jobs", "Background jobs", HealthRules.jobsLevel(s.platform()),
                j == null ? "Not available" : nz(HealthRules.num(j, "servers")) + " server(s) · "
                        + (HealthRules.num(j, "newest_heartbeat_age_seconds") == null ? "no heartbeat"
                           : "heartbeat " + HealthRules.num(j, "newest_heartbeat_age_seconds") + " s ago"),
                j == null ? "" : nz(HealthRules.num(j, "failed_last_15m")) + " failed in 15 min · "
                        + nz(HealthRules.num(j, "failed_last_24h")) + " in 24 h"));

        Integer pct = HealthRules.connectionsPct(s.platform());
        t.add(tile("database", "Database", HealthRules.databaseLevel(s.platform()),
                pct == null ? "Not available" : HealthRules.connections(s.platform()) + " of "
                        + HealthRules.num(s.platform(), "max_connections") + " connections (" + pct + "%)",
                s.platform() == null ? "" : "longest query " + nz(HealthRules.num(s.platform(), "longest_active_query_seconds"))
                        + " s · idle in transaction " + nz(HealthRules.num(s.platform(), "oldest_idle_in_transaction_seconds")) + " s"));
        return t;
    }

    private static String nz(Long v) {
        return v == null ? "0" : v.toString();
    }

    private static Map<String, Object> tile(String key, String label, Level level, String line1, String line2) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("level", level.wire());
        m.put("lines", List.of(line1, line2));
        return m;
    }

    static Map<String, Object> tenantRow(TenantInput t, Instant now) {
        return tenantRow(t, now, now, id -> null);
    }

    static Map<String, Object> tenantRow(TenantInput t, Instant now, Instant computedAt,
                                         java.util.function.Function<UUID, String> shopDomain) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tenantId", t.tenantId().toString());
        r.put("name", t.name());
        if (computedAt == null) {
            r.put("computing", true);
            r.put("level", Level.GREY.wire());
            return r;
        }
        r.put("computedAt", computedAt.toString());
        var f = t.facts();
        if (f == null) {
            r.put("unavailable", true);
            r.put("level", Level.GREY.wire());
            return r;
        }
        List<TenantInput> one = List.of(t);
        Level sh = HealthRules.shopifyLevel(one, now), bo = HealthRules.bostaLevel(one, now);
        r.put("level", (sh.ordinal() >= bo.ordinal() && sh != Level.GREY ? sh : bo).wire());
        Map<String, Object> shopify = new LinkedHashMap<>();
        shopify.put("level", sh.wire());
        shopify.put("received15m", f.received15m());
        shopify.put("processed15m", f.processed15m());
        shopify.put("received1h", f.received1h());
        shopify.put("processed1h", f.processed1h());
        shopify.put("failed1h", f.failed1h());
        if (f.oldestUnprocessedAt() != null) {
            shopify.put("oldestUnprocessedMinutes", Duration.between(f.oldestUnprocessedAt(), now).toMinutes());
        }
        r.put("shopify", shopify);
        Map<String, Object> bosta = new LinkedHashMap<>();
        bosta.put("level", bo.wire());
        bosta.put("account", f.bostaAccount());
        bosta.put("keyRejected", f.bostaKeyRejected());
        bosta.put("pollNeeded", f.bostaPollNeeded());
        if (f.bostaLastPolledAt() != null) {
            bosta.put("lastPolledAt", f.bostaLastPolledAt().toString());
            bosta.put("minutesSincePoll", Duration.between(f.bostaLastPolledAt(), now).toMinutes());
        }
        bosta.put("errors1h", f.bostaErrors1h());
        r.put("bosta", bosta);
        List<Map<String, Object>> ds = new ArrayList<>();
        for (var d : f.disconnectedStores()) {
            Map<String, Object> m = new LinkedHashMap<>();
            String dom = d.shopDomain() != null ? d.shopDomain() : shopDomain.apply(d.storeId());
            if (dom != null) m.put("shopDomain", dom);
            if (d.disconnectedAt() != null) m.put("disconnectedAt", d.disconnectedAt().toString());
            m.put("webhooksLastHour", d.webhooksLastHour());
            ds.add(m);
        }
        r.put("disconnectedStores", ds);
        return r;
    }

    /** Firing alerts + those resolved in the last 24 h, newest first. */
    List<Map<String, Object>> alerts() {
        try {
            Map<UUID, String> names = new LinkedHashMap<>();
            for (Tenant t : loop.tenants()) names.put(t.id(), t.name());
            return db.jdbc().query("""
                    SELECT rule_key, tenant_id, first_fired_at, last_seen_at, last_notified_at, resolved_at, details::text
                      FROM admin_alert_state
                     WHERE resolved_at IS NULL OR resolved_at > now() - interval '24 hours'
                     ORDER BY (resolved_at IS NULL) DESC, first_fired_at DESC LIMIT 200""", (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("rule", rs.getString("rule_key"));
                UUID tid = (UUID) rs.getObject("tenant_id");
                if (tid != null) {
                    m.put("tenantId", tid.toString());
                    m.put("tenantName", names.getOrDefault(tid, "—"));
                }
                m.put("firing", rs.getTimestamp("resolved_at") == null);
                m.put("firstFiredAt", iso(rs.getTimestamp("first_fired_at")));
                m.put("lastSeenAt", iso(rs.getTimestamp("last_seen_at")));
                if (rs.getTimestamp("last_notified_at") != null) m.put("lastNotifiedAt", iso(rs.getTimestamp("last_notified_at")));
                if (rs.getTimestamp("resolved_at") != null) m.put("resolvedAt", iso(rs.getTimestamp("resolved_at")));
                try {
                    m.put("numbers", JSON.readValue(rs.getString("details"), new TypeReference<Map<String, Object>>() {}));
                } catch (Exception e) {
                    m.put("numbers", Map.of());
                }
                return m;
            });
        } catch (RuntimeException e) {
            log.warn("admin alert state unreadable ({})", e.getClass().getSimpleName());
            return List.of();
        }
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }

    static final Set<String> PLATFORM_KEYS = Set.of("db_size_bytes", "max_connections", "connections_by_state",
            "longest_active_query_seconds", "oldest_idle_in_transaction_seconds", "statements", "jobrunr");
}
