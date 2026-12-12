package com.traceability.admin.merchants;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.merchants.ActivityStatus.Signals;
import com.traceability.admin.merchants.ActivityStatus.Status;
import com.traceability.admin.merchants.AdminTenantFlags.Flags;
import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTenantLoop.Tenant;
import com.traceability.admin.search.Masking;
import com.traceability.admin.snapshot.TenantDirectory;
import com.traceability.admin.snapshot.TenantSnapshots;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Super admin A3a — the Merchants page: one row per tenant, the signups tab, the demo leads tab, and read-only
 * duplicate / junk hints (never an action). Since A3p the per-tenant facts come from the background snapshot
 * ({@link TenantSnapshots}, one SELECT — the page never loops over tenants) and the masked owner contact, shop domains
 * and duplicate keys from {@link TenantDirectory} (memory, never stored); the founder flags are read fresh on every load
 * (so an edit shows at once) and the status is classified then ({@link ActivityStatus}). A tenant with no snapshot row
 * yet is {@code computing}; one whose read failed is {@code unavailable}.
 *
 * <p>Customer / owner data leaves here MASKED ({@link Masking}); the unmasked owner email / phone is only ever sent by
 * the existing {@code POST /reveal} (entity type {@code user}, step-up + audit), a demo lead's by
 * {@link #revealDemoLead}. Duplicate hints compare HMACs (a key made at startup, never stored).
 *
 * <p>Every load writes ONE admin_audit_log row {@code merchants_list} (view, rows, unavailable) — no PII.
 */
@Service
public class MerchantsService {

    /** A name that looks like a test account (hint only). */
    static final Pattern TEST_LIKE = Pattern.compile(
            "(?iu)(^|[^\\p{L}\\p{N}])(test|testing|tst|demo|dummy|fake|sample|tmp|temp|asdf|qwerty|xxx+|foo|bar|example)"
                    + "([^\\p{L}\\p{N}]|\\d|$)|^\\s*[\\p{N}\\p{P}\\s]*$|^.{0,2}$");

    public static final int DEMO_LEADS_LIMIT = 500;
    private static final org.slf4j.Logger TIMING = org.slf4j.LoggerFactory.getLogger("com.traceability.admin.timing");


    private final AdminTenantLoop loop;
    private final AdminTenantFlags flags;
    private final AdminDb db;
    private final AdminAudit audit;
    private final TenantSnapshots snapshots;
    private final TenantDirectory directory;

    public MerchantsService(AdminTenantLoop loop, AdminTenantFlags flags, AdminDb db, AdminAudit audit,
                            TenantSnapshots snapshots, TenantDirectory directory) {
        this.loop = loop;
        this.flags = flags;
        this.db = db;
        this.audit = audit;
        this.snapshots = snapshots;
        this.directory = directory;
    }

    /**
     * One tenant, masked; {@code signals} without the founder test flag (merged per load). {@code computing}: no
     * snapshot row yet. {@code shipped30} null: the tier left the last-30-days numbers out (a flagged tenant).
     */
    record Entry(Tenant tenant, boolean computing, boolean unavailable, Instant computedAt, boolean demoOrSimulated,
                 Signals signals, List<String> couriers, Map<String, Object> shopify, Long shipped30,
                 Integer packedPct, Integer barcodedPct, long openPortalRequests, UUID ownerUserId, String ownerEmail,
                 String ownerPhone, List<String> shopDomains, List<Map<String, String>> duplicateHints) {}

    /** {@code at}: the newest snapshot row (when the page's data was last refreshed); {@code oldestAt}: the oldest. */
    record Snapshot(Instant at, Instant oldestAt, List<Entry> entries) {}

    // ── views ───────────────────────────────────────────────────────────────────────────────────────────────────

    public Map<String, Object> merchants(AdminPrincipal p, Client client) {
        long t0 = System.nanoTime();
        try {
            return merchantsTimed(p, client);
        } finally {
            TIMING.info("admin endpoint timing view=merchants ms={}", com.traceability.admin.platform.AdminTimings.ms(t0));
        }
    }

    private Map<String, Object> merchantsTimed(AdminPrincipal p, Client client) {
        Snapshot s = snapshot();
        Map<UUID, Flags> f = flags.all();
        Instant now = Instant.now();
        List<Map<String, Object>> rows = new ArrayList<>();
        int unavailable = 0;
        for (Entry e : s.entries()) {
            if (e.unavailable()) unavailable++;
            rows.add(row(e, f.getOrDefault(e.tenant().id(), Flags.NONE), now));
        }
        auditList(p, client, "merchants", rows.size(), unavailable);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", s.at().toString());
        if (s.oldestAt() != null) out.put("oldestAt", s.oldestAt().toString());
        out.put("statuses", statuses());
        out.put("rows", rows);
        return out;
    }

    public Map<String, Object> signups(AdminPrincipal p, Client client) {
        long t0 = System.nanoTime();
        try {
            return signupsTimed(p, client);
        } finally {
            TIMING.info("admin endpoint timing view=signups ms={}", com.traceability.admin.platform.AdminTimings.ms(t0));
        }
    }

    private Map<String, Object> signupsTimed(AdminPrincipal p, Client client) {
        Snapshot s = snapshot();
        Map<UUID, Flags> f = flags.all();
        Instant now = Instant.now();
        List<Map<String, Object>> rows = new ArrayList<>();
        s.entries().stream()
                .sorted(Comparator.comparing((Entry e) -> e.tenant().createdAt(),
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .forEach(e -> {
                    Flags fl = f.getOrDefault(e.tenant().id(), Flags.NONE);
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("tenantId", e.tenant().id().toString());
                    r.put("name", e.tenant().name());
                    r.put("createdAt", iso(e.tenant().createdAt()));
                    if (e.computing()) {
                        r.put("computing", true);
                    } else if (e.unavailable()) {
                        r.put("unavailable", true);
                    } else {
                        Status st = status(e, fl, now);
                        r.put("status", st.wire);
                        r.put("statusLabel", st.label);
                        if (e.ownerUserId() != null) r.put("ownerUserId", e.ownerUserId().toString());
                        put(r, "ownerEmail", e.ownerEmail());
                        put(r, "ownerPhone", e.ownerPhone());
                        r.put("shopDomains", e.shopDomains());
                    }
                    r.put("hints", hints(e, fl, now));
                    rows.add(r);
                });
        auditList(p, client, "signups", rows.size(), (int) s.entries().stream().filter(Entry::unavailable).count());
        return Map.of("asOf", s.at().toString(), "rows", rows);
    }

    public Map<String, Object> demoLeads(AdminPrincipal p, Client client) {
        List<Map<String, Object>> rows = db.jdbc().query("""
                SELECT id, name, email, phone, source, consented_at, created_at FROM demo_leads
                 ORDER BY created_at DESC, id DESC LIMIT ?""", (rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", rs.getObject("id", UUID.class).toString());
            put(r, "name", Masking.name(rs.getString("name")));
            put(r, "email", Masking.email(rs.getString("email")));
            put(r, "phone", Masking.phone(rs.getString("phone")));
            r.put("source", rs.getString("source"));
            r.put("consented", rs.getTimestamp("consented_at") != null);
            r.put("createdAt", iso(ts(rs.getTimestamp("created_at"))));
            return r;
        }, DEMO_LEADS_LIMIT);
        auditList(p, client, "demo_leads", rows.size(), 0);
        return Map.of("rows", rows, "limit", DEMO_LEADS_LIMIT);
    }

    public static final Set<String> DEMO_LEAD_FIELDS = Set.of("name", "email", "phone");

    /** A demo lead's unmasked field — step-up within 5 min, audited {@code reveal} (never the value). */
    public Map<String, Object> revealDemoLead(AdminPrincipal p, UUID id, String field, Client client) {
        if (!p.steppedUp(Instant.now())) throw AdminException.stepUpRequired();
        if (id == null || field == null || !DEMO_LEAD_FIELDS.contains(field)) {
            throw AdminException.badRequest("NOT_REVEALABLE", "That field can't be revealed.");
        }
        List<String> v = db.jdbc().queryForList("SELECT " + field + " FROM demo_leads WHERE id = ?", String.class, id);
        if (v.isEmpty() || v.get(0) == null) throw AdminException.notFound();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("entityType", "demo_lead");
        d.put("entityId", id.toString());
        d.put("field", field);
        audit.record(p.adminUserId(), "reveal", client.ip(), client.userAgent(), d);
        return Map.of("value", v.get(0));
    }

    public Map<String, Object> flagsOf(UUID tenantId) {
        return flagsJson(flags.get(tenantId));
    }

    public Map<String, Object> updateFlags(AdminPrincipal p, UUID tenantId, AdminTenantFlags.Change c, Client client) {
        return flagsJson(flags.update(p, tenantId, c, client));
    }

    /**
     * A4a purge finder: per tenant, the Merchants page's masked owner email, shop domains and duplicate hints (the same
     * in-memory HMACs — never a plaintext contact). Tenants not in the snapshot are left out.
     */
    public Map<UUID, Map<String, Object>> cards(java.util.Collection<UUID> tenantIds) {
        Map<UUID, Map<String, Object>> out = new java.util.LinkedHashMap<>();
        for (Entry e : snapshot().entries()) {
            if (!tenantIds.contains(e.tenant().id())) continue;
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("ownerEmail", e.ownerEmail());
            m.put("shopDomains", e.shopDomains());
            m.put("duplicateHints", e.duplicateHints());
            m.put("demoOrSimulated", e.demoOrSimulated());
            out.put(e.tenant().id(), m);
        }
        return out;
    }

    // ── snapshot ────────────────────────────────────────────────────────────────────────────────────────────────

    /** Built per load from the stored snapshot (one SELECT) and the in-memory directory — never a per-tenant read. */
    Snapshot snapshot() {
        List<Tenant> tenants = loop.tenants();
        Map<UUID, TenantSnapshots.Row> rows = snapshots.all();
        Map<UUID, TenantDirectory.Entry> dir = directory.all();
        // The tenants sharing each duplicate key (HMACs from the directory — never a plaintext owner contact).
        Map<String, List<UUID>> byKey = new HashMap<>();
        for (Tenant t : tenants) {
            TenantDirectory.Entry d = dir.get(t.id());
            if (d == null) continue;
            for (String k : d.dupKeys().keySet()) byKey.computeIfAbsent(k, x -> new ArrayList<>()).add(t.id());
        }
        Map<UUID, String> names = new HashMap<>();
        for (Tenant t : tenants) names.put(t.id(), t.name());

        Instant newest = null, oldest = null;
        List<Entry> entries = new ArrayList<>();
        for (Tenant t : tenants) {
            TenantSnapshots.Row row = rows.get(t.id());
            TenantDirectory.Entry d = dir.get(t.id());
            if (row != null && row.computedAt() != null) {
                if (newest == null || row.computedAt().isAfter(newest)) newest = row.computedAt();
                if (oldest == null || row.computedAt().isBefore(oldest)) oldest = row.computedAt();
            }
            List<Map<String, String>> dups = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            if (d != null) {
                for (Map.Entry<String, String> k : d.dupKeys().entrySet()) {
                    for (UUID other : byKey.getOrDefault(k.getKey(), List.of())) {
                        if (other.equals(t.id()) || !seen.add(k.getValue() + ":" + other)) continue;
                        String what = switch (k.getValue()) {
                            case "email" -> "owner email";
                            case "phone" -> "owner phone";
                            default -> "Shopify store";
                        };
                        dups.add(Map.of("kind", "duplicate", "match", k.getValue(), "otherTenantId", other.toString(),
                                "label", "Same " + what + " as " + names.getOrDefault(other, "another merchant")));
                    }
                }
            }
            if (row == null || row.computedAt() == null) {
                entries.add(new Entry(t, true, false, null, false, null, List.of(), null, null, null, null, 0, null,
                        null, null, List.of(), dups));
                continue;
            }
            MerchantFacts.Facts f = row.merchants();
            if (f == null) {
                entries.add(new Entry(t, false, true, row.computedAt(), false, null, List.of(), null, null, null, null, 0,
                        null, null, null, List.of(), dups));
                continue;
            }
            boolean anyStore = !f.stores().isEmpty();
            boolean connected = f.stores().stream().anyMatch(st -> "connected".equals(st.status()));
            Signals sig = new Signals(false, anyStore, connected, f.pieces(), f.lastActivityAt(), f.lastPackingAt());
            List<String> couriers = new ArrayList<>(f.couriers());
            if (f.genericCourier()) couriers.add("other");
            List<String> domains = new ArrayList<>();
            for (MerchantFacts.Store st : f.stores()) {
                String dom = directory.shopDomain(t.id(), st.id());
                if (dom != null) domains.add(dom);
            }
            boolean with30 = f.orders30() != null;
            entries.add(new Entry(t, false, false, row.computedAt(), f.demo() || f.simulated(), sig, couriers,
                    shopify(t.id(), f), with30 ? f.shipped30() : null,
                    with30 ? pct(f.packed30(), f.shipped30()) : null, with30 ? pct(f.trackedLines30(), f.lines30()) : null,
                    f.openPortalRequests(), f.ownerUserId(), d == null ? null : d.maskedEmail(),
                    d == null ? null : d.maskedPhone(), domains, dups));
        }
        Instant at = newest == null ? Instant.now() : newest;
        return new Snapshot(at, oldest, entries);
    }

    // ── rows ────────────────────────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> row(Entry e, Flags fl, Instant now) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tenantId", e.tenant().id().toString());
        r.put("name", e.tenant().name());
        r.put("createdAt", iso(e.tenant().createdAt()));
        r.put("flags", flagsJson(fl));
        if (e.computing()) {
            r.put("computing", true);
            r.put("hints", hints(e, fl, now));
            return r;
        }
        r.put("computedAt", iso(e.computedAt()));
        if (e.unavailable()) {
            r.put("unavailable", true);
            r.put("hints", hints(e, fl, now));
            return r;
        }
        Status st = status(e, fl, now);
        r.put("status", st.wire);
        r.put("statusLabel", st.label);
        r.put("couriers", e.couriers());
        r.put("shopify", e.shopify());
        r.put("pieces", e.signals().pieces());
        put(r, "barcodedPct", e.barcodedPct());
        if (e.shipped30() != null) {
            r.put("shippedLast30Days", e.shipped30());
        } else {
            r.put("partial", true); // a flagged tenant: the last-30-days numbers aren't computed (SnapshotTiers)
        }
        put(r, "packedInTracedPct", e.packedPct());
        r.put("openPortalRequests", e.openPortalRequests());
        put(r, "lastActivityAt", iso(e.signals().lastActivityAt()));
        r.put("hints", hints(e, fl, now));
        return r;
    }

    private static Status status(Entry e, Flags fl, Instant now) {
        Signals s = e.signals();
        boolean test = fl.isTest() || e.demoOrSimulated();
        return ActivityStatus.classify(new Signals(test, s.storeEver(), s.storeConnected(), s.pieces(),
                s.lastActivityAt(), s.lastPackingAt()), now);
    }

    private static List<Map<String, String>> hints(Entry e, Flags fl, Instant now) {
        List<Map<String, String>> h = new ArrayList<>(e.duplicateHints());
        if (TEST_LIKE.matcher(e.tenant().name() == null ? "" : e.tenant().name()).find() && !fl.isTest()) {
            h.add(Map.of("kind", "test_like_name", "label", "Name looks like a test account"));
        }
        if (!e.unavailable() && !e.computing() && !fl.isTest() && !e.demoOrSimulated()
                && ActivityStatus.noActivityAfterSignup(e.tenant().createdAt(), e.signals(), now)) {
            h.add(Map.of("kind", "no_activity", "label",
                    "Signed up over " + ActivityStatus.JUNK_AFTER.toDays() + " days ago, no activity"));
        }
        return h;
    }

    private Map<String, Object> shopify(UUID tenantId, MerchantFacts.Facts f) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (f.stores().isEmpty()) {
            m.put("state", "none");
            return m;
        }
        boolean connected = f.stores().stream().anyMatch(s -> "connected".equals(s.status()));
        m.put("state", connected ? "connected" : "disconnected");
        List<String> domains = new ArrayList<>();
        for (MerchantFacts.Store st : f.stores()) {
            String d = directory.shopDomain(tenantId, st.id());
            if (d != null) domains.add(d);
        }
        m.put("shopDomains", domains);
        if (!connected) {
            f.stores().stream().filter(s -> s.disconnectedAt() != null)
                    .max(Comparator.comparing(MerchantFacts.Store::disconnectedAt))
                    .ifPresent(s -> {
                        m.put("disconnectedAt", s.disconnectedAt().toString());
                        put(m, "disconnectReason", s.disconnectReason());
                    });
            if (!m.containsKey("disconnectReason")) {
                f.stores().stream().filter(s -> !"disconnected".equals(s.status())).findFirst()
                        .ifPresent(s -> m.put("storeStatus", s.status()));
            }
        }
        return m;
    }

    private static List<Map<String, String>> statuses() {
        List<Map<String, String>> out = new ArrayList<>();
        for (Status s : Status.values()) out.add(Map.of("key", s.wire, "label", s.label));
        return out;
    }

    private static Map<String, Object> flagsJson(Flags f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("isTest", f.isTest());
        m.put("ignoreInHealth", f.ignoreInHealth());
        put(m, "note", f.note());
        put(m, "updatedAt", iso(f.updatedAt()));
        return m;
    }

    private void auditList(AdminPrincipal p, Client client, String view, int rows, int unavailable) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("view", view);
        d.put("rows", rows);
        if (unavailable > 0) d.put("unavailable", unavailable);
        audit.record(p.adminUserId(), "merchants_list", client.ip(), client.userAgent(), d);
    }

    static Integer pct(long part, long whole) {
        return whole <= 0 ? null : (int) Math.round(100.0 * part / whole);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static String iso(Instant i) {
        return i == null ? null : i.toString();
    }

    private static void put(Map<String, ? super Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }
}
