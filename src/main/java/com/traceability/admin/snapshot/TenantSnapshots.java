package com.traceability.admin.snapshot;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.admin.AdminDb;
import com.traceability.admin.billing.BillingFacts;
import com.traceability.admin.merchants.AdminTenantFlags;
import com.traceability.admin.merchants.AdminTenantFlags.Flags;
import com.traceability.admin.merchants.MerchantFacts;
import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTenantLoop.Tenant;
import com.traceability.admin.platform.AdminTimings;
import com.traceability.admin.platform.TenantHealthFacts;
import com.traceability.admin.snapshot.SnapshotTiers.Decision;
import com.traceability.admin.snapshot.SnapshotTiers.Reason;
import com.traceability.admin.snapshot.SnapshotTiers.Tier;
import com.traceability.admin.stock.StockSyncFacts;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Super admin A3p — THE background snapshot of the panel's per-tenant facts, and the ONE writer of
 * {@code admin_tenant_snapshot} (admin pool, traced_admin).
 *
 * <p><b>Compute</b> ({@link #run}, every 5 min from {@link AdminSnapshotJob}): sequential, one tenant at a time, each
 * section read under {@code TenantContext.runAs(tenant)} on app_user + RLS by the SAME readers A3 used live —
 * {@link MerchantFacts}, {@link TenantHealthFacts}, {@link StockSyncFacts} (each a read-only transaction with a 5 s
 * statement timeout) — so the numbers are the same by construction. What is computed and how often:
 * {@link SnapshotTiers}. A section that fails is left out of the row and named in {@code error}
 * ("section:ExceptionClass"); the run moves on to the next tenant. Runs never overlap: a run that finds one still going
 * is skipped ({@code running}).
 *
 * <p><b>Billing</b> (A5a): {@link BillingFacts#readCore} is read for EVERY tenant on EVERY run — a tenant that isn't
 * due only gets its {@code billing} section replaced ({@link #refreshBilling}) — because the billing founder alerts need
 * facts at most 10 minutes old whatever the tenant's tier; {@link BillingFacts#readUsage} (effective plan + counts)
 * follows the tier like the other sections. Sections: {@code billing} / {@code billingUsage}; error names {@code billing}
 * / {@code planusage}.
 *
 * <p><b>Stored</b>: counts, timestamps, statuses, booleans and ids only ({@link #SNAPSHOT}); for billing also plan codes,
 * Kashier's short result codes (scrubbed) and the card's brand + last 4 — never a token, reference or payload. The owner's e-mail / phone
 * and the shop domains are stripped before writing and kept masked / hashed in {@link TenantDirectory} (memory).
 *
 * <p><b>Read</b> ({@link #all}, {@link #one}): one SELECT on the admin pool — the pages never loop over tenants.
 */
@Service
public class TenantSnapshots {

    private static final Logger log = LoggerFactory.getLogger(TenantSnapshots.class);

    /** Writes NON_NULL only — the stripped fields (owner contact, shop domains) simply aren't there. */
    static final ObjectMapper SNAPSHOT = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    public static final int FORMAT = 1;

    private final AdminDb db;
    private final AdminTenantLoop loop;
    private final AdminTenantFlags flags;
    private final MerchantFacts merchants;
    private final TenantHealthFacts health;
    private final StockSyncFacts stock;
    private final BillingFacts billing;
    private final TenantDirectory directory;
    private final Clock clock;
    private final Instant startedAt;
    private final Duration startupGrace;
    private final AtomicBoolean running = new AtomicBoolean();

    public TenantSnapshots(AdminDb db, AdminTenantLoop loop, AdminTenantFlags flags, MerchantFacts merchants,
                           TenantHealthFacts health, StockSyncFacts stock, BillingFacts billing,
                           TenantDirectory directory,
                           @Value("${traced.admin.snapshot.startup-grace-seconds:600}") long startupGraceSeconds) {
        this.db = db;
        this.loop = loop;
        this.flags = flags;
        this.merchants = merchants;
        this.health = health;
        this.stock = stock;
        this.billing = billing;
        this.directory = directory;
        this.clock = Clock.systemUTC();
        this.startedAt = clock.instant();
        this.startupGrace = Duration.ofSeconds(startupGraceSeconds);
    }

    public boolean enabled() {
        return db.available();
    }

    public boolean running() {
        return running.get();
    }

    // ── rows ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** One tenant's stored snapshot; a section is null when it wasn't computed (tier) or its read failed (error). */
    public record Row(UUID tenantId, Instant computedAt, Tier tier, Reason reason, MerchantFacts.Facts merchants,
                      TenantHealthFacts.Facts health, StockSyncFacts.Summary stock, String error,
                      BillingFacts.Core billing, BillingFacts.Usage billingUsage) {
        public Row(UUID tenantId, Instant computedAt, Tier tier, Reason reason, MerchantFacts.Facts merchants,
                   TenantHealthFacts.Facts health, StockSyncFacts.Summary stock, String error) {
            this(tenantId, computedAt, tier, reason, merchants, health, stock, error, null, null);
        }

        /** When the billing core was read (A5a: every run, whatever the tier); null = never. */
        public Instant billingAt() {
            return billing == null ? null : billing.at();
        }

        /** A section the tier computes but this run couldn't read. */
        public boolean failed(String section) {
            return error != null && List.of(error.split(", ")).stream().anyMatch(e -> e.startsWith(section + ":"));
        }

        /** The tier left the last-30-days numbers / the stock summary out (a flagged tenant). */
        public boolean partial() {
            return reason == Reason.FLAGGED;
        }
    }

    public Map<UUID, Row> all() {
        Map<UUID, Row> out = new HashMap<>();
        db.jdbc().query("SELECT tenant_id, computed_at, tier, metrics::text AS metrics, error FROM admin_tenant_snapshot",
                rs -> {
                    Row r = parse((UUID) rs.getObject("tenant_id"), rs.getTimestamp("computed_at"), rs.getString("tier"),
                            rs.getString("metrics"), rs.getString("error"));
                    out.put(r.tenantId(), r);
                });
        return out;
    }

    public Row one(UUID tenantId) {
        List<Row> r = db.jdbc().query("SELECT tenant_id, computed_at, tier, metrics::text AS metrics, error "
                        + "FROM admin_tenant_snapshot WHERE tenant_id = ?",
                (rs, i) -> parse((UUID) rs.getObject("tenant_id"), rs.getTimestamp("computed_at"), rs.getString("tier"),
                        rs.getString("metrics"), rs.getString("error")), tenantId);
        return r.isEmpty() ? null : r.get(0);
    }

    static Row parse(UUID tenantId, Timestamp computedAt, String tier, String metrics, String error) {
        try {
            JsonNode m = SNAPSHOT.readTree(metrics == null ? "{}" : metrics);
            Reason reason = m.hasNonNull("reason") ? Reason.valueOf(m.get("reason").asText().toUpperCase()) : null;
            return new Row(tenantId, computedAt == null ? null : computedAt.toInstant(), Tier.of(tier), reason,
                    section(m, "merchants", MerchantFacts.Facts.class),
                    section(m, "health", TenantHealthFacts.Facts.class),
                    section(m, "stock", StockSyncFacts.Summary.class), error,
                    section(m, "billing", BillingFacts.Core.class), section(m, "billingUsage", BillingFacts.Usage.class));
        } catch (Exception e) {
            log.warn("admin snapshot row unreadable tenant={} ({})", tenantId, e.getClass().getSimpleName());
            return new Row(tenantId, computedAt == null ? null : computedAt.toInstant(), Tier.of(tier), null, null, null,
                    null, "snapshot:" + e.getClass().getSimpleName());
        }
    }

    private static <T> T section(JsonNode m, String key, Class<T> type) throws Exception {
        JsonNode n = m.get(key);
        return n == null || n.isNull() ? null : SNAPSHOT.treeToValue(n, type);
    }

    // ── staleness (founder alerts) ───────────────────────────────────────────────────────────────────────────────

    /**
     * @param known   false during the first minutes after startup (the job hasn't had a chance) — never alert then
     * @param overdue tenants whose row is missing or older than its tier allows ({@link SnapshotTiers#overdue})
     */
    public record Staleness(boolean known, int overdue, Long oldestRowMinutes) {
        public boolean stale() {
            return known && overdue > 0;
        }
    }

    public Staleness staleness(Map<UUID, Row> rows, List<Tenant> tenants, Instant now) {
        if (now.isBefore(startedAt.plus(startupGrace))) return new Staleness(false, 0, null);
        int overdue = 0;
        Instant oldest = null;
        for (Tenant t : tenants) {
            Row r = rows.get(t.id());
            if (r == null || SnapshotTiers.overdue(r.tier(), r.computedAt(), now)) {
                overdue++;
                if (r != null && r.computedAt() != null && (oldest == null || r.computedAt().isBefore(oldest))) {
                    oldest = r.computedAt();
                }
            }
        }
        return new Staleness(true, overdue, oldest == null ? null : Duration.between(oldest, now).toMinutes());
    }

    // ── compute ──────────────────────────────────────────────────────────────────────────────────────────────────

    public record RunResult(boolean ran, int tenants, int computed, int skipped, int identityReads, int failed,
                            Map<Tier, Integer> byTier, long ms) {}

    /**
     * One run. {@code force} recomputes every tenant whatever its tier's interval (the list pages' "Refresh now").
     * Skipped (returns ran = false) while another run is still going.
     */
    public RunResult run(boolean force) {
        if (!enabled()) return new RunResult(false, 0, 0, 0, 0, 0, Map.of(), 0);
        if (!running.compareAndSet(false, true)) {
            log.info("admin snapshot run skipped: the previous run is still going");
            return new RunResult(false, 0, 0, 0, 0, 0, Map.of(), 0);
        }
        try {
            return runLocked(force);
        } finally {
            running.set(false);
        }
    }

    private RunResult runLocked(boolean force) {
        long t0 = System.nanoTime();
        AdminTimings.drain();
        Instant now = clock.instant();
        List<Tenant> tenants = loop.tenants();
        Map<UUID, Flags> f = flags.all();
        Map<UUID, Row> rows = all();
        Set<UUID> ids = new HashSet<>();
        for (Tenant t : tenants) ids.add(t.id());
        directory.retainOnly(ids);

        int computed = 0, skipped = 0, identity = 0, failed = 0, billingRefreshed = 0, billingFailed = 0;
        Map<Tier, Integer> byTier = new HashMap<>();
        List<long[]> perTenant = new ArrayList<>();
        List<UUID> order = new ArrayList<>();
        for (Tenant t : tenants) {
            Flags fl = f.getOrDefault(t.id(), Flags.NONE);
            Row prev = rows.get(t.id());
            boolean flagged = fl.isTest() || fl.ignoreInHealth();
            if (!force && prev != null
                    && !SnapshotTiers.due(prev.tier(), prev.reason(), prev.computedAt(), flagged, now)) {
                skipped++;
                if (!directory.has(t.id())) {
                    identity += identity(t.id()) ? 1 : 0;
                }
                if (refreshBilling(t.id())) billingRefreshed++;
                else billingFailed++;
                continue;
            }
            long ts = System.nanoTime();
            Row r = compute(t.id(), fl, prev);
            long ms = AdminTimings.ms(ts);
            perTenant.add(new long[] {ms, order.size()});
            order.add(t.id());
            if (log.isDebugEnabled()) log.debug("admin snapshot timing tenant={} tier={} ms={}", t.id(), r.tier().wire(), ms);
            computed++;
            if (r.error() != null) failed++;
            byTier.merge(r.tier(), 1, Integer::sum);
        }
        perTenant.sort((a, b) -> Long.compare(b[0], a[0]));
        StringBuilder slow = new StringBuilder();
        for (int i = 0; i < Math.min(3, perTenant.size()); i++) {
            slow.append(i == 0 ? "" : ",").append(order.get((int) perTenant.get(i)[1])).append('=').append(perTenant.get(i)[0]);
        }
        long ms = AdminTimings.ms(t0);
        log.info("admin snapshot timing run force={} tenants={} computed={} active={} dormant={} quiet={} skipped={} "
                        + "identity={} failed={} ms={} slowest=[{}] groups={} billingRefreshed={} billingFailed={}",
                force, tenants.size(), computed,
                byTier.getOrDefault(Tier.ACTIVE, 0), byTier.getOrDefault(Tier.DORMANT, 0),
                byTier.getOrDefault(Tier.QUIET, 0), skipped, identity, failed, ms, slow, AdminTimings.drain(),
                billingRefreshed, billingFailed);
        return new RunResult(true, tenants.size(), computed, skipped, identity, failed, byTier, ms);
    }

    /** "Refresh now" on a merchant's page: recompute this one tenant inline. Null when no such tenant. */
    public Row refreshOne(UUID tenantId) {
        if (loop.tenants().stream().noneMatch(t -> t.id().equals(tenantId))) return null;
        return compute(tenantId, flags.get(tenantId), one(tenantId));
    }

    /** Fills the directory for a tenant that isn't due (once per process). */
    private boolean identity(UUID tenantId) {
        try {
            MerchantFacts.Identity id = TenantContext.runAs(tenantId, () -> merchants.readIdentity(tenantId));
            directory.put(tenantId, id.ownerUserId(), id.ownerEmail(), id.ownerPhone(), id.stores());
            return true;
        } catch (RuntimeException e) {
            log.warn("admin snapshot identity read unavailable tenant={} ({})", tenantId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * A5a — a tenant that isn't due: re-read its billing core and replace only that section of its row (the other
     * sections keep their tier's cadence; computed_at is untouched, the core carries its own {@code at}). A failed
     * read leaves the old core, which ages out of the alerts' 10-minute window (unknown, never resolved).
     */
    boolean refreshBilling(UUID tenantId) {
        try {
            BillingFacts.Core c = TenantContext.runAs(tenantId, () -> billing.readCore(tenantId));
            String json = SNAPSHOT.writeValueAsString(c);
            AdminTimings.time("snapshot.billing_write", () -> db.jdbc().update(
                    "UPDATE admin_tenant_snapshot SET metrics = jsonb_set(metrics, '{billing}', ?::jsonb) WHERE tenant_id = ?",
                    json, tenantId));
            return true;
        } catch (Exception e) {
            log.warn("admin snapshot billing read unavailable tenant={} ({})", tenantId, e.getClass().getSimpleName());
            return false;
        }
    }

    Row compute(UUID tenantId, Flags fl, Row prev) {
        boolean flagged = fl.isTest() || fl.ignoreInHealth();
        List<String> errors = new ArrayList<>();
        Instant now = clock.instant();

        MerchantFacts.Facts mf = read(tenantId, "merchants", errors,
                () -> flagged ? merchants.readCore(tenantId) : merchants.read(tenantId));
        if (mf != null) directory.put(tenantId, mf.ownerUserId(), mf.ownerEmail(), mf.ownerPhone(), mf.stores());
        TenantHealthFacts.Facts hf = fl.ignoreInHealth() ? null
                : read(tenantId, "health", errors, () -> health.read(tenantId));

        Decision d;
        if (mf != null) {
            boolean connected = mf.stores().stream().anyMatch(s -> "connected".equals(s.status()));
            d = SnapshotTiers.decide(new SnapshotTiers.Inputs(fl.isTest(), fl.ignoreInHealth(), connected, mf.pieces(),
                    mf.lastActivityAt(), mf.lastOrderAt(), live(hf)), now);
        } else if (flagged) {
            d = new Decision(Tier.QUIET, Reason.FLAGGED);
        } else {
            // The core couldn't be read: keep trying every run until it can.
            d = new Decision(Tier.ACTIVE, Reason.NONE);
        }
        StockSyncFacts.Summary ss = d.full() ? strip(read(tenantId, "stock", errors, () -> stock.summary(tenantId))) : null;
        BillingFacts.Core bc = read(tenantId, "billing", errors, () -> billing.readCore(tenantId));
        BillingFacts.Usage bu = read(tenantId, "planusage", errors, () -> billing.readUsage(tenantId));

        ObjectNode m = SNAPSHOT.createObjectNode();
        m.put("v", FORMAT);
        m.put("reason", d.reason().name().toLowerCase());
        if (mf != null) m.set("merchants", SNAPSHOT.valueToTree(strip(mf)));
        if (hf != null) m.set("health", SNAPSHOT.valueToTree(strip(hf)));
        if (ss != null) m.set("stock", SNAPSHOT.valueToTree(ss));
        if (bc != null) m.set("billing", SNAPSHOT.valueToTree(bc));
        if (bu != null) m.set("billingUsage", SNAPSHOT.valueToTree(bu));
        String error = errors.isEmpty() ? null : String.join(", ", errors);
        if (error != null && error.length() > 500) error = error.substring(0, 500);
        String json = m.toString();
        String err = error;
        AdminTimings.time("snapshot.write", () -> db.jdbc().update("""
                INSERT INTO admin_tenant_snapshot (tenant_id, computed_at, tier, metrics, error)
                VALUES (?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET computed_at = EXCLUDED.computed_at, tier = EXCLUDED.tier,
                       metrics = EXCLUDED.metrics, error = EXCLUDED.error""",
                tenantId, Timestamp.from(now), d.tier().wire(), json, err));
        return new Row(tenantId, now, d.tier(), d.reason(), mf == null ? null : strip(mf), hf == null ? null : strip(hf),
                ss, err, bc, bu);
    }

    private <T> T read(UUID tenantId, String section, List<String> errors, Supplier<T> r) {
        try {
            return TenantContext.runAs(tenantId, r::get);
        } catch (RuntimeException e) {
            errors.add(section + ":" + e.getClass().getSimpleName());
            log.warn("admin snapshot {} read unavailable tenant={} ({})", section, tenantId, e.getClass().getSimpleName());
            return null;
        }
    }

    /** Live integration traffic / need, from the health facts (unknown = false). */
    static boolean live(TenantHealthFacts.Facts h) {
        if (h == null) return false;
        return h.received1h() > 0 || h.oldestUnprocessedAt() != null || h.bostaPollNeeded() || h.bostaErrors1h() > 0
                || h.disconnectedStores().stream().anyMatch(s -> s.webhooksLastHour() > 0);
    }

    /** No owner contact, no shop domain — those stay in {@link TenantDirectory}. */
    public static MerchantFacts.Facts strip(MerchantFacts.Facts f) {
        List<MerchantFacts.Store> stores = f.stores().stream()
                .map(s -> new MerchantFacts.Store(s.id(), null, s.status(), s.disconnectedAt(), s.reconnectedAt(),
                        s.disconnectReason())).toList();
        return new MerchantFacts.Facts(f.demo(), f.simulated(), f.genericCourier(), f.couriers(), stores, f.pieces(),
                f.lastActivityAt(), f.lastPackingAt(), f.lastOrderAt(), f.orders30(), f.openPortalRequests(),
                f.ownerUserId(), null, null);
    }

    /** The stored stock row keeps the last error's text only through {@link SnapshotErrorText#scrub}. */
    public static StockSyncFacts.Summary strip(StockSyncFacts.Summary s) {
        if (s == null || s.lastError() == null) return s;
        StockSyncFacts.LastError e = s.lastError();
        return new StockSyncFacts.Summary(s.storeConnected(), s.storeStatus(), s.syncEnabled(), s.hold(), s.setup(),
                s.adjustments(), s.batches(),
                new StockSyncFacts.LastError(e.source(), e.at(), e.errorClass(), SnapshotErrorText.scrub(e.message())),
                s.mainLinked(), s.locationProblems(), s.drift());
    }

    public static TenantHealthFacts.Facts strip(TenantHealthFacts.Facts h) {
        List<TenantHealthFacts.DisconnectedStore> ds = h.disconnectedStores().stream()
                .map(s -> new TenantHealthFacts.DisconnectedStore(s.storeId(), null, s.disconnectedAt(), s.webhooksLastHour()))
                .toList();
        return new TenantHealthFacts.Facts(h.received15m(), h.processed15m(), h.received1h(), h.processed1h(),
                h.failed1h(), h.oldestUnprocessedAt(), h.bostaAccount(), h.bostaKeyRejected(), h.bostaPollNeeded(),
                h.bostaLastPolledAt(), h.bostaErrors1h(), ds);
    }
}
