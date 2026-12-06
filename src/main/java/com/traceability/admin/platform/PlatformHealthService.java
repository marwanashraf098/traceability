package com.traceability.admin.platform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.merchants.AdminTenantFlags;
import com.traceability.admin.platform.AdminTenantLoop.Result;
import com.traceability.admin.platform.AdminTenantLoop.Tenant;
import com.traceability.admin.platform.HealthRules.Level;
import com.traceability.admin.platform.HealthRules.TenantInput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A3b — the Health page and the founder alerts' input. Platform aggregates come from hatch #19
 * ({@code admin_platform_health()}, admin pool); each tenant's integration health from {@link TenantHealthFacts} under
 * {@link AdminTenantLoop} (runAs + RLS, 5 s per tenant, one failing tenant = "unavailable"). Tenants flagged
 * ignore_in_health are not read at all and are listed separately. Cached 60 s for the page; the alert job always
 * reads fresh ({@link #fresh()}).
 */
@Service
public class PlatformHealthService {

    private static final Logger log = LoggerFactory.getLogger(PlatformHealthService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminDb db;
    private final AdminTenantLoop loop;
    private final TenantHealthFacts facts;
    private final AdminTenantFlags flags;
    private final AdminAudit audit;
    private final TtlCache<Snapshot> cache = new TtlCache<>();

    public PlatformHealthService(AdminDb db, AdminTenantLoop loop, TenantHealthFacts facts, AdminTenantFlags flags,
                                 AdminAudit audit, @Value("${traced.admin.alerts.enabled:false}") boolean alertsEnabled) {
        this.alertsEnabled = alertsEnabled;
        this.db = db;
        this.loop = loop;
        this.facts = facts;
        this.flags = flags;
        this.audit = audit;
    }

    public record Snapshot(Instant at, Map<String, Object> platform, List<TenantInput> tenants, List<Tenant> ignored) {}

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

    Snapshot load() {
        Map<String, Object> platform = platform();
        Map<UUID, AdminTenantFlags.Flags> f = flags.all();
        List<Tenant> all = loop.tenants();
        List<Tenant> watched = new ArrayList<>(), ignored = new ArrayList<>();
        for (Tenant t : all) {
            AdminTenantFlags.Flags fl = f.get(t.id());
            if (fl != null && fl.ignoreInHealth()) ignored.add(t);
            else watched.add(t);
        }
        List<TenantInput> inputs = new ArrayList<>();
        for (Result<TenantHealthFacts.Facts> r : loop.forEach(watched, "health", facts::read)) {
            inputs.add(new TenantInput(r.tenant().id(), r.tenant().name(), r.value()));
        }
        return new Snapshot(Instant.now(), platform, inputs, ignored);
    }

    public Snapshot snapshot() {
        return cache.get(this::load);
    }

    /** For the alert job: always a fresh read, which then also serves the page for the next 60 s. */
    public Snapshot fresh() {
        cache.invalidate();
        return cache.get(this::load);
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
        out.put("tiles", tiles(s, now));
        List<Map<String, Object>> rows = new ArrayList<>();
        int unavailable = 0;
        for (TenantInput t : s.tenants()) {
            Map<String, Object> r = tenantRow(t, now);
            if (t.facts() == null) unavailable++;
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
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tenantId", t.tenantId().toString());
        r.put("name", t.name());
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
            m.put("shopDomain", d.shopDomain());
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
