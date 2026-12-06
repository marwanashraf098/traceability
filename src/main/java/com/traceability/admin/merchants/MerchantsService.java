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
import com.traceability.admin.platform.AdminTenantLoop.Result;
import com.traceability.admin.platform.AdminTenantLoop.Tenant;
import com.traceability.admin.platform.TtlCache;
import com.traceability.admin.search.IdentifierDetector;
import com.traceability.admin.search.Masking;
import com.traceability.integrations.shopify.ShopDomainNormalizer;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Super admin A3a — the Merchants page: one row per tenant, the signups tab, the demo leads tab, and read-only
 * duplicate / junk hints (never an action). Facts come from {@link MerchantFacts} per tenant through
 * {@link AdminTenantLoop} and are cached {@link TtlCache#DEFAULT_TTL}; the founder flags are read fresh on every load
 * (so an edit shows at once) and the status is classified then ({@link ActivityStatus}).
 *
 * <p>Customer / owner data leaves here MASKED ({@link Masking}); the unmasked owner email / phone is only ever sent by
 * the existing {@code POST /reveal} (entity type {@code user}, step-up + audit), a demo lead's by
 * {@link #revealDemoLead}. Duplicate hints compare HMACs (a key made at startup, never stored) of the owner email,
 * phone and shop domains — the cached snapshot holds no plaintext owner email or phone.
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
    private final MerchantFacts facts;
    private final AdminTenantFlags flags;
    private final AdminDb db;
    private final AdminAudit audit;
    private final TtlCache<Snapshot> cache = new TtlCache<>();
    private final byte[] dupKey = new byte[32];

    public MerchantsService(AdminTenantLoop loop, MerchantFacts facts, AdminTenantFlags flags, AdminDb db,
                            AdminAudit audit) {
        this.loop = loop;
        this.facts = facts;
        this.flags = flags;
        this.db = db;
        this.audit = audit;
        new SecureRandom().nextBytes(dupKey);
    }

    /** One tenant, masked; {@code signals} without the founder test flag (merged per load). */
    record Entry(Tenant tenant, boolean unavailable, boolean demoOrSimulated, Signals signals, List<String> couriers,
                 Map<String, Object> shopify, long shipped30, Integer packedPct, Integer barcodedPct,
                 long openPortalRequests, UUID ownerUserId, String ownerEmail, String ownerPhone,
                 List<String> shopDomains, List<Map<String, String>> duplicateHints) {}

    record Snapshot(Instant at, List<Entry> entries) {}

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
                    if (e.unavailable()) {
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

    // ── snapshot ────────────────────────────────────────────────────────────────────────────────────────────────

    Snapshot snapshot() {
        return cache.get(this::load);
    }

    void invalidate() {
        cache.invalidate();
    }

    private Snapshot load() {
        List<Tenant> tenants = loop.tenants();
        List<Result<MerchantFacts.Facts>> results = loop.forEach(tenants, "merchants", facts::read);
        // HMACs of the owner email / phone / shop domains → the tenants that share each (never stored).
        Map<String, List<UUID>> byKey = new HashMap<>();
        Map<UUID, Map<String, String>> keysOf = new HashMap<>();
        for (Result<MerchantFacts.Facts> r : results) {
            if (r.unavailable()) continue;
            Map<String, String> keys = new LinkedHashMap<>();
            MerchantFacts.Facts f = r.value();
            String email = f.ownerEmail() == null ? null : f.ownerEmail().strip().toLowerCase(Locale.ROOT);
            if (email != null && !email.isEmpty()) keys.put(hmac("email:" + email), "email");
            String phone = f.ownerPhone() == null ? null
                    : IdentifierDetector.canonicalPhone(f.ownerPhone().replaceAll("\\s+", ""));
            if (phone != null) keys.put(hmac("phone:" + phone), "phone");
            for (MerchantFacts.Store st : f.stores()) {
                String d = shop(st.shopDomain());
                if (d != null) keys.put(hmac("shop:" + d), "shop");
            }
            keysOf.put(r.tenant().id(), keys);
            for (String k : keys.keySet()) byKey.computeIfAbsent(k, x -> new ArrayList<>()).add(r.tenant().id());
        }
        Map<UUID, String> names = new HashMap<>();
        for (Tenant t : tenants) names.put(t.id(), t.name());

        List<Entry> entries = new ArrayList<>();
        for (Result<MerchantFacts.Facts> r : results) {
            Tenant t = r.tenant();
            if (r.unavailable()) {
                entries.add(new Entry(t, true, false, null, List.of(), null, 0, null, null, 0, null, null, null,
                        List.of(), List.of()));
                continue;
            }
            MerchantFacts.Facts f = r.value();
            List<Map<String, String>> dups = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (Map.Entry<String, String> k : keysOf.getOrDefault(t.id(), Map.of()).entrySet()) {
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
            boolean anyStore = !f.stores().isEmpty();
            boolean connected = f.stores().stream().anyMatch(s -> "connected".equals(s.status()));
            Signals sig = new Signals(false, anyStore, connected, f.pieces(), f.lastActivityAt(), f.lastPackingAt());
            List<String> couriers = new ArrayList<>(f.couriers());
            if (f.genericCourier()) couriers.add("other");
            entries.add(new Entry(t, false, f.demo() || f.simulated(), sig, couriers, shopify(f), f.shipped30(),
                    pct(f.packed30(), f.shipped30()), pct(f.trackedLines30(), f.lines30()), f.openPortalRequests(),
                    f.ownerUserId(), Masking.email(f.ownerEmail()), Masking.phone(f.ownerPhone()),
                    f.stores().stream().map(MerchantFacts.Store::shopDomain).toList(), dups));
        }
        return new Snapshot(Instant.now(), entries);
    }

    // ── rows ────────────────────────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> row(Entry e, Flags fl, Instant now) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tenantId", e.tenant().id().toString());
        r.put("name", e.tenant().name());
        r.put("createdAt", iso(e.tenant().createdAt()));
        r.put("flags", flagsJson(fl));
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
        r.put("shippedLast30Days", e.shipped30());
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
        if (!e.unavailable() && !fl.isTest() && !e.demoOrSimulated()
                && ActivityStatus.noActivityAfterSignup(e.tenant().createdAt(), e.signals(), now)) {
            h.add(Map.of("kind", "no_activity", "label",
                    "Signed up over " + ActivityStatus.JUNK_AFTER.toDays() + " days ago, no activity"));
        }
        return h;
    }

    private static Map<String, Object> shopify(MerchantFacts.Facts f) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (f.stores().isEmpty()) {
            m.put("state", "none");
            return m;
        }
        boolean connected = f.stores().stream().anyMatch(s -> "connected".equals(s.status()));
        m.put("state", connected ? "connected" : "disconnected");
        m.put("shopDomains", f.stores().stream().map(MerchantFacts.Store::shopDomain).toList());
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

    private String hmac(String v) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(dupKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(v.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String shop(String raw) {
        try {
            return ShopDomainNormalizer.normalize(raw).shopDomain();
        } catch (ShopDomainNormalizer.NotShopifyAddress e) {
            return raw == null || raw.isBlank() ? null : raw.strip().toLowerCase(Locale.ROOT);
        }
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
