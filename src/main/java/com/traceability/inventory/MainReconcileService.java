package com.traceability.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.*;

/**
 * Shopify Main-location reconciler ("check-up") — R1 report-only (V201, approved 2026-11-02) + R2 write mode (V203,
 * approved 2026-11-04: Traced Main = Traced for every store, fixed automatically).
 *
 * R2: a store in traced.main-reconcile.write-shops ('all' = every store; empty = none — the safe default), with
 * report-only off and a Part 1 cutoff set, gets writes, through {@link MainReconcileWriter} only (named writes 8 and 9):
 * Part 1 claims are sent once each, confirmed differences are written with a compare-and-set against a fresh read.
 * Every other store stays report-only exactly as R1.
 *
 * For one tenant, per variant: Traced's target for Shopify's Traced Main Warehouse ({@link MainReconcileRules}) against
 * Shopify's ON-HAND there, recorded on main_reconcile_runs / main_reconcile_diffs, plus Part 1's would-be subtracts
 * (main_reconcile_part1_claims, status 'report_only'). <b>It never writes to Shopify</b>: the only gateway methods it
 * calls are the read-only {@code fetchMainLevels} / {@code fetchMainLevelsPage} (and the item-id read). Write mode is
 * R2; while {@code traced.main-reconcile.report-only} is on (the default) there is no write path to reach, and turning
 * it off refuses to start ({@link #setReportOnly}) until R2 exists.
 *
 * Order of work: store-level checks (allowlist, store, main linked, IncrementRecoveryRules.holdReason — inactive /
 * deleted location → skipped run, the existing shopify_location_inactive alert is the merchant's warning) → Shopify
 * read, with NO DB transaction open → ONE transaction under the seed's per-tenant pg_advisory_xact_lock: Part 1, then
 * the target and every skip, the two-run rule, diffs, the variant state and the run's counts.
 *
 * Two-run rule: a difference is confirmed only when the same delta was first seen ≥ confirm-after-minutes earlier
 * (delta_since, the first Shopify read that saw it) and no orders/updated / orders/cancelled / inventory_levels/update
 * for the variant arrived since then (variant_state.last_event_at). An unconfirmed difference is re-queued to be read
 * again once that time has passed.
 *
 * Runs on the caller's JdbcTemplate (app_user + RLS) inside TenantContext.runAs (MainReconcileJob).
 */
@Service
public class MainReconcileService {

    private static final Logger log = LoggerFactory.getLogger(MainReconcileService.class);
    private static final int EVAL_CHUNK = 1000;
    /** Variants per write transaction in a run's results phase (2026-11-15: short row-lock holds). */
    static final int WRITE_BATCH = 200;
    /** A queued run that found the tenant lock held (sweep / seed / activation): skipped, its variants stay queued. */
    static final String TENANT_BUSY = "tenant_busy";
    /** Postgres uuid order (unsigned bytes) = lowercase text order; THE lock order for main_reconcile_variant_state. */
    static final Comparator<UUID> VARIANT_ORDER = Comparator.comparing(UUID::toString);

    /** U1a: the tenant has a Keep-mode ('leave') bazar transfer — only then is the Keep-bazar fast path read. */
    static final String KEEP_BAZAR_EXISTS_SQL =
        "SELECT EXISTS (SELECT 1 FROM bazar_events be JOIN transfers t ON t.id = be.transfer_id AND t.tenant_id = be.tenant_id " +
        "WHERE be.tenant_id = ? AND t.shopify_sync_mode = 'leave')";

    private static final String INSERT_DIFF_SQL =
        "INSERT INTO main_reconcile_diffs (tenant_id, run_id, variant_id, status, skip_reason, " +
        "custody_at_main, away_counted, fulfilled_from_main, part1_owed, target, shopify_on_hand, " +
        "shopify_available, shopify_committed, shopify_damaged, traced_damaged, delta, delta_since, " +
        "unfulfilled_shipped, unfulfilled_shipped_raw, note, fulfilled_unpicked, fulfilled_elsewhere_unshipped) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String UPSERT_STATE_SQL =
        "INSERT INTO main_reconcile_variant_state AS s (tenant_id, variant_id, last_checked_at, " +
        "  last_run_id, last_delta, delta_since, pending_since, pending_touched_at, pending_source) " +
        "VALUES (?, ?, ?, ?, ?, ?, CASE WHEN ?::timestamptz IS NULL THEN NULL ELSE now() END, ?, " +
        "        CASE WHEN ?::timestamptz IS NULL THEN NULL ELSE 'recheck' END) " +
        "ON CONFLICT (tenant_id, variant_id) DO UPDATE SET last_checked_at = EXCLUDED.last_checked_at, " +
        "  last_run_id = EXCLUDED.last_run_id, last_delta = EXCLUDED.last_delta, delta_since = EXCLUDED.delta_since, " +
        "  pending_since = CASE WHEN EXCLUDED.pending_touched_at IS NULL THEN s.pending_since " +
        "                       ELSE COALESCE(s.pending_since, now()) END, " +
        "  pending_touched_at = CASE WHEN EXCLUDED.pending_touched_at IS NULL THEN s.pending_touched_at " +
        "                       ELSE LEAST(COALESCE(s.pending_touched_at, EXCLUDED.pending_touched_at), EXCLUDED.pending_touched_at) END, " +
        "  pending_source = CASE WHEN EXCLUDED.pending_touched_at IS NULL THEN s.pending_source ELSE 'recheck' END";

    public record Level(boolean stocked, int onHand, int available, int committed, int damaged) {
        static final Level UNSTOCKED = new Level(false, 0, 0, 0, 0);
    }

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final TransactionTemplate tx;
    private final ShopifyGateway shopify;
    private final ShopifyTokenProvider tokenProvider;
    private final StoreRepository storeRepository;
    private final InventoryItemIdService itemIds;
    private final ObjectMapper mapper = new ObjectMapper();
    /** Part 1's candidate lines, cached per order by row version (MainReconcilePart1Lines). */
    private final MainReconcilePart1Lines part1Lines;

    private boolean enabled = false;
    private Set<String> shops = Set.of();
    private int confirmAfterMinutes = 10;
    private int part1WindowDays = 30;
    private int debounceSeconds = 60;
    /**
     * U1a cap: a variant whose pending mark is a bazar one (pending_source 'bazar:…', BazarKeepModeQueue) is due at
     * most this long after its FIRST pending mark, however many more sales keep touching it — a size selling more than
     * once a minute would otherwise keep postponing its run past the debounce. Webhook / claim marks: unchanged.
     */
    private int keepBazarMaxWaitSeconds = 180;
    private int queueBatch = 500;
    private int cancelledFulfillmentWindowMinutes = 60;
    private int storeSkipRowMinutes = 60;
    private int retentionDays = 14;
    private boolean reportOnly = true;
    private boolean writeAll = false;
    private Set<String> writeShops = Set.of();
    private Set<String> writeExclude = Set.of();
    private int brakeUnits = 20;
    private int brakePercent = 10;
    private int brakeRealertHours = 24;
    private MainReconcileAlerter alerter;
    private java.time.Instant part1Since = null;
    /** shop domain → its opted-in elsewhere locations (fulfilled_elsewhere_unshipped). Empty = none anywhere. */
    private Map<String, List<ElsewhereLocation>> elsewhere = Map.of();
    private int ambiguousHoldMinutes = 60;
    private int pendingStaleMinutes = 15;

    public MainReconcileService(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyGateway shopify,
                                ShopifyTokenProvider tokenProvider, StoreRepository storeRepository) {
        this.jdbc            = jdbc;
        this.named           = new NamedParameterJdbcTemplate(jdbc);
        this.part1Lines      = new MainReconcilePart1Lines(this.named);
        this.tx              = new TransactionTemplate(txm);
        this.shopify         = shopify;
        this.tokenProvider   = tokenProvider;
        this.storeRepository = storeRepository;
        this.itemIds         = new InventoryItemIdService(jdbc, txm, shopify);
    }

    // ── configuration ───────────────────────────────────────────────────────────────────────────────────────────

    /** R2: false allows writes — still only for stores in write-shops, and only with a Part 1 cutoff set. */
    @Autowired
    public void setReportOnly(@Value("${traced.main-reconcile.report-only:true}") boolean reportOnly) { this.reportOnly = reportOnly; }

    /** Write allowlist: comma-separated shop domains; 'all' = every store; empty = no writes anywhere. */
    @Autowired
    public void setWriteShops(@Value("${traced.main-reconcile.write-shops:}") String csv) {
        Set<String> s = new HashSet<>();
        boolean all = false;
        if (csv != null) for (String x : csv.split(",")) {
            String t = x.trim().toLowerCase(Locale.ROOT);
            if (t.equals("all")) all = true;
            else if (!t.isEmpty()) s.add(t);
        }
        this.writeAll = all;
        this.writeShops = Set.copyOf(s);
    }

    /**
     * Write exclusions: comma-separated myshopify domains that never write, whatever write-shops says (exclude wins).
     * They keep running report-only. An entry that isn't a myshopify domain stops startup — a typo here would let the
     * store write.
     */
    @Autowired
    public void setWriteExclude(@Value("${traced.main-reconcile.write-exclude:}") String csv) {
        Set<String> s = new TreeSet<>();
        if (csv != null) for (String x : csv.split(",")) {
            String t = x.trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) continue;
            if (!t.matches("[a-z0-9][a-z0-9-]*\\.myshopify\\.com")) {
                throw new IllegalArgumentException("traced.main-reconcile.write-exclude: '" + x.trim() +
                    "' is not a <handle>.myshopify.com domain");
            }
            s.add(t);
        }
        this.writeExclude = Collections.unmodifiableSet(s);
    }

    /** Big-change brake: a write run is held when its confirmed differences move more than max(units, percent% of on_hand). */
    @Autowired
    public void setBrakeUnits(@Value("${traced.main-reconcile.brake-units:20}") int units) {
        if (units < 0) throw new IllegalArgumentException("traced.main-reconcile.brake-units must be >= 0");
        this.brakeUnits = units;
    }
    @Autowired
    public void setBrakePercent(@Value("${traced.main-reconcile.brake-percent:10}") int percent) {
        if (percent < 0) throw new IllegalArgumentException("traced.main-reconcile.brake-percent must be >= 0");
        this.brakePercent = percent;
    }
    /** A held store is alerted again only after it was back under the limit, or after this many hours. */
    @Autowired
    public void setBrakeRealertHours(@Value("${traced.main-reconcile.brake-realert-hours:24}") int h) { this.brakeRealertHours = h; }

    @Autowired(required = false)
    public void setAlerter(MainReconcileAlerter alerter) { this.alerter = alerter; }

    /**
     * R2 fix 1: Part 1 only for fulfillments created at/after this instant (ISO-8601, set to the R2 deploy time).
     * Unset → no cutoff (R1 behaviour) and no writes anywhere.
     */
    @Autowired
    public void setPart1Since(@Value("${traced.main-reconcile.part1-since:}") String iso) {
        this.part1Since = (iso == null || iso.isBlank()) ? null : java.time.OffsetDateTime.parse(iso.trim()).toInstant();
    }

    /** One opted-in elsewhere location: Shopify fulfillments there at/after since are counted by the target (E). */
    public record ElsewhereLocation(String shop, String locationNum, java.time.Instant since) {}

    private static final java.util.regex.Pattern ELSEWHERE_ENTRY = java.util.regex.Pattern.compile(
        "([a-z0-9][a-z0-9-]*\\.myshopify\\.com):([0-9]+)@(\\S+)");

    /**
     * fulfilled_elsewhere_unshipped opt-in (2026-12-02): comma-separated {@code <handle>.myshopify.com:<numeric Shopify
     * location id>@<ISO-8601 instant with offset>}. Only those locations' fulfillments created at/after the instant are
     * counted. A malformed entry, an instant without an offset or the same shop + location twice stops startup — a typo
     * here would subtract the wrong stock at Main. Empty = no store (byte-identical to before).
     */
    @Autowired
    public void setElsewhereLocations(@Value("${traced.main-reconcile.elsewhere-locations:}") String csv) {
        Map<String, List<ElsewhereLocation>> out = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        if (csv != null) for (String x : csv.split(",")) {
            String t = x.trim();
            if (t.isEmpty()) continue;
            java.util.regex.Matcher m = ELSEWHERE_ENTRY.matcher(t.toLowerCase(Locale.ROOT));
            if (!m.matches()) {
                throw new IllegalArgumentException("traced.main-reconcile.elsewhere-locations: '" + t +
                    "' is not <handle>.myshopify.com:<location id>@<ISO-8601 instant with offset>");
            }
            java.time.Instant since;
            try {
                since = java.time.OffsetDateTime.parse(t.substring(t.indexOf('@') + 1)).toInstant();
            } catch (java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException("traced.main-reconcile.elsewhere-locations: '" + t +
                    "' — the since is not an ISO-8601 instant with an offset (e.g. 2026-11-23T00:00+02:00)");
            }
            if (!seen.add(m.group(1) + ":" + m.group(2))) {
                throw new IllegalArgumentException("traced.main-reconcile.elsewhere-locations: " + m.group(1) + ":" +
                    m.group(2) + " is listed twice");
            }
            out.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(new ElsewhereLocation(m.group(1), m.group(2), since));
        }
        Map<String, List<ElsewhereLocation>> frozen = new TreeMap<>();
        out.forEach((k, v) -> frozen.put(k, List.copyOf(v)));
        this.elsewhere = Collections.unmodifiableMap(frozen);
    }

    /** The store's opted-in elsewhere locations (empty when none). */
    List<ElsewhereLocation> elsewhereFor(String shopDomain) {
        if (shopDomain == null) return List.of();
        return elsewhere.getOrDefault(shopDomain.trim().toLowerCase(Locale.ROOT), List.of());
    }

    /** A failed_ambiguous claim older than this is settled by a reconcile write; younger skips the variant. */
    @Autowired
    public void setAmbiguousHoldMinutes(@Value("${traced.main-reconcile.ambiguous-hold-minutes:60}") int m) { this.ambiguousHoldMinutes = m; }
    /** A Part 1 claim left 'pending' (sent, no outcome recorded) this long becomes failed_ambiguous. */
    @Autowired
    public void setPendingStaleMinutes(@Value("${traced.main-reconcile.pending-stale-minutes:15}") int m) { this.pendingStaleMinutes = m; }

    @Autowired
    public void setEnabled(@Value("${traced.main-reconcile.enabled:false}") boolean enabled) { this.enabled = enabled; }

    /** Staged rollout: comma-separated shop domains; empty = every store (SHOPIFY_OAUTH_UPGRADE_SHOPS semantics). */
    @Autowired
    public void setShops(@Value("${traced.main-reconcile.shops:}") String csv) {
        Set<String> s = new HashSet<>();
        if (csv != null) for (String x : csv.split(",")) {
            String t = x.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) s.add(t);
        }
        this.shops = Set.copyOf(s);
    }

    @Autowired
    public void setConfirmAfterMinutes(@Value("${traced.main-reconcile.confirm-after-minutes:10}") int m) { this.confirmAfterMinutes = m; }
    @Autowired
    public void setPart1WindowDays(@Value("${traced.main-reconcile.part1-window-days:30}") int d) { this.part1WindowDays = d; }
    @Autowired
    public void setDebounceSeconds(@Value("${traced.main-reconcile.debounce-seconds:60}") int s) { this.debounceSeconds = s; }
    @Autowired
    public void setKeepBazarMaxWaitSeconds(@Value("${traced.main-reconcile.keep-bazar-max-wait-seconds:180}") int s) {
        this.keepBazarMaxWaitSeconds = s;
    }
    @Autowired
    public void setQueueBatch(@Value("${traced.main-reconcile.queue-batch:500}") int n) { this.queueBatch = n; }

    /** A cancelled / errored fulfillment younger than this skips its variant (Shopify may re-fulfill); older → ignored. */
    @Autowired
    public void setCancelledFulfillmentWindowMinutes(
            @Value("${traced.main-reconcile.cancelled-fulfillment-window-minutes:60}") int m) { this.cancelledFulfillmentWindowMinutes = m; }
    /** At most one store-level skipped run row per store per this many minutes. */
    @Autowired
    public void setStoreSkipRowMinutes(@Value("${traced.main-reconcile.store-skip-row-minutes:60}") int m) { this.storeSkipRowMinutes = m; }
    /** Runs and their diffs older than this are deleted by the sweep job (Part 1 claims are kept). */
    @Autowired
    public void setRetentionDays(@Value("${traced.main-reconcile.retention-days:14}") int d) { this.retentionDays = d; }

    public boolean enabled() { return enabled; }
    public int retentionDays() { return retentionDays; }
    public int debounceSeconds() { return debounceSeconds; }

    /**
     * Writes for this store: report-only off, a Part 1 cutoff set, the store in write-shops ('all' or listed) AND not in
     * write-exclude (exclude wins).
     */
    boolean writeEnabled(String shopDomain) {
        if (reportOnly || part1Since == null) return false;
        String d = shopDomain == null ? null : shopDomain.trim().toLowerCase(Locale.ROOT);
        if (d != null && writeExclude.contains(d)) return false;
        return writeAll || (d != null && writeShops.contains(d));
    }

    /**
     * Bazar U1d — would Main reconcile actually WRITE to Shopify for this tenant's store? The global switch on, the
     * tenant's active store in the staged rollout ({@link #allowlisted}) and a write store ({@link #writeEnabled}:
     * report-only off, a Part 1 cutoff, in write-shops and not in write-exclude). No active store → false. The same
     * configuration the runs use — never parsed again. Keep-mode bazars ('leave') rely on this: their sales only come
     * off Shopify through reconcile's writes (BazarService refuses 'leave' when this is false). Caller's tenant context.
     */
    public boolean writesFor(UUID tenantId) {
        if (!enabled || tenantId == null) return false;
        StoreRepository.Store store = storeRepository.findActiveStoreByTenant(tenantId).orElse(null);
        return store != null && allowlisted(store.shopDomain()) && writeEnabled(store.shopDomain());
    }

    /** The effective write configuration, for the startup log (MainReconcileJob). */
    String describeWriteConfig() {
        String mode = !enabled ? "disabled"
            : reportOnly ? "report-only (TRACED_MAIN_RECONCILE_REPORT_ONLY=true)"
            : part1Since == null ? "report-only (no TRACED_MAIN_RECONCILE_PART1_SINCE)"
            : writeAll ? "write: all stores"
            : writeShops.isEmpty() ? "report-only (TRACED_MAIN_RECONCILE_WRITE_SHOPS empty)"
            : "write: listed stores " + new TreeSet<>(writeShops);
        return "mode=" + mode + ", exclude=" + writeExclude + ", elsewhere=" + elsewhere.values().stream()
            .flatMap(List::stream).map(e -> e.shop() + ":" + e.locationNum() + "@" + e.since()).toList() + ", brake=max(" + brakeUnits + " units, " + brakePercent +
               "% of Shopify on_hand at Main), re-alert after " + brakeRealertHours + " h";
    }

    Set<String> writeExclude() { return writeExclude; }

    @jakarta.annotation.PostConstruct
    void warnMisconfigured() {
        if (!reportOnly && (writeAll || !writeShops.isEmpty()) && part1Since == null) {
            log.warn("Main reconcile: report-only is off and write-shops is set, but part1-since is not — NO writes " +
                     "until TRACED_MAIN_RECONCILE_PART1_SINCE is set");
        }
    }

    boolean allowlisted(String shopDomain) {
        return shops.isEmpty() || (shopDomain != null && shops.contains(shopDomain.trim().toLowerCase(Locale.ROOT)));
    }

    // ── entry points ────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The debounced per-variant run: variants queued and untouched for debounce-seconds — or, for a bazar mark, pending
     * for keep-bazar-max-wait-seconds since the first mark (U1a cap). Returns the run id or null.
     */
    public UUID runQueued(UUID tenantId) {
        requireTenant(tenantId);
        // 2026-11-15 (prod lock waits / pile-up): a queued run never waits behind a sweep, the seed or an activation —
        // while one of them runs for this tenant it is skipped, its variants stay queued, and the next minute retries.
        if (tenantBusy(tenantId)) {
            log.debug("Main reconcile queue tenant={}: a sweep / seed holds the tenant — skipped, variants stay queued", tenantId);
            return null;
        }
        List<UUID> due = tx.execute(s -> jdbc.queryForList(
            "SELECT variant_id FROM main_reconcile_variant_state WHERE tenant_id = ? AND pending_since IS NOT NULL " +
            "  AND (pending_touched_at < now() - ? * interval '1 second' " +
            "       OR (pending_source LIKE 'bazar:%' AND pending_since <= now() - ? * interval '1 second')) " +
            "ORDER BY pending_since LIMIT ?",
            UUID.class, tenantId, debounceSeconds, keepBazarMaxWaitSeconds, queueBatch));
        if (due == null || due.isEmpty()) return null;
        return run(tenantId, "variant", due, null, true);
    }

    public UUID runVariants(UUID tenantId, Collection<UUID> variantIds) {
        requireTenant(tenantId);
        return run(tenantId, "variant", new ArrayList<>(variantIds), null, false);
    }

    /** A sweep of this tenant is running (started in the last 2 h), or the tenant's lock is held right now. */
    boolean tenantBusy(UUID tenantId) {
        return Boolean.TRUE.equals(tx.execute(s -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM main_reconcile_runs WHERE tenant_id = ? AND kind = 'sweep' " +
            "               AND status = 'running' AND started_at > now() - interval '2 hours') " +
            "    OR NOT pg_try_advisory_xact_lock(hashtext(?)::bigint)",
            Boolean.class, tenantId, tenantId.toString())));
    }

    public UUID runSweep(UUID tenantId) {
        return runSweep(tenantId, 1);
    }

    /**
     * One store's run in a sweep: attempt 1, or 2 = its one retry later in the same sweep (MainReconcileJob).
     * The attempt is only recorded on the run row (main_reconcile_runs.sweep_attempt, V214) — it changes nothing the
     * run computes or writes.
     */
    public UUID runSweep(UUID tenantId, int attempt) {
        requireTenant(tenantId);
        if (attempt != 1 && attempt != 2) throw new IllegalArgumentException("sweep attempt must be 1 or 2");
        return run(tenantId, "sweep", null, attempt, false);
    }

    /** True when this run ended 'failed' (a store-level skip, or no run row at all, is not a failure). */
    public boolean runFailed(UUID tenantId, UUID runId) {
        requireTenant(tenantId);
        if (runId == null) return false;
        return Boolean.TRUE.equals(tx.execute(s -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM main_reconcile_runs WHERE id = ? AND tenant_id = ? AND status = 'failed')",
            Boolean.class, runId, tenantId)));
    }

    /** How many of the store's most recent sweeps failed in a row, and the last one's error. */
    public record SweepStreak(int failedInARow, String lastError) {}

    /**
     * The store's sweeps, newest first, each decided by its LAST attempt: a retry (attempt 2) stands for its sweep and
     * hides that sweep's failed first attempt; a first attempt with no retry stands alone. Runs still 'running' (a
     * restart left them) are not outcomes and are passed over. Counts the leading failed sweeps (stops at the first that
     * completed or was skipped). Looks at the last 20 finished sweep runs — enough for any streak worth alerting on.
     */
    public SweepStreak consecutiveFailedSweeps(UUID tenantId) {
        requireTenant(tenantId);
        List<Map<String, Object>> rows = tx.execute(s -> jdbc.queryForList(
            "SELECT status, COALESCE(sweep_attempt, 1) AS attempt, error FROM main_reconcile_runs " +
            "WHERE tenant_id = ? AND kind = 'sweep' AND status IN ('completed', 'skipped', 'failed') " +
            "ORDER BY started_at DESC, id DESC LIMIT 20", tenantId));
        int failed = 0;
        String lastError = null;
        boolean skipFirstAttempt = false;
        for (Map<String, Object> r : rows == null ? List.<Map<String, Object>>of() : rows) {
            int attempt = ((Number) r.get("attempt")).intValue();
            if (skipFirstAttempt && attempt == 1) { skipFirstAttempt = false; continue; }   // the retried first attempt
            skipFirstAttempt = attempt == 2;
            if (!"failed".equals(r.get("status"))) break;
            if (failed == 0) lastError = (String) r.get("error");
            failed++;
        }
        return new SweepStreak(failed, lastError);
    }

    /** The store's shop domain, for the internal alert (null when the tenant has no active store). */
    public String shopDomain(UUID tenantId) {
        requireTenant(tenantId);
        return storeRepository.findActiveStoreByTenant(tenantId).map(StoreRepository.Store::shopDomain).orElse(null);
    }

    private static void requireTenant(UUID tenantId) {
        if (!tenantId.equals(TenantContext.require())) throw new IllegalStateException("tenant context mismatch");
    }

    // ── the run ─────────────────────────────────────────────────────────────────────────────────────────────────

    private record Main(UUID id, String gid, String syncStatus) {
        String numeric() { return gid == null ? null : gid.replaceAll("^.*/", ""); }
    }

    private UUID run(UUID tenantId, String kind, List<UUID> variantIds, Integer sweepAttempt, boolean tryLock) {
        if (!enabled) return null;   // global kill switch: no reads, no writes
        StoreRepository.Store store = storeRepository.findActiveStoreByTenant(tenantId).orElse(null);
        if (store != null && !allowlisted(store.shopDomain())) {
            // Not in the staged rollout: no run row; drop what was queued so the queue job doesn't re-pick it every minute.
            clearQueue(tenantId, null, tx.execute(s -> jdbc.queryForObject("SELECT now()", Timestamp.class)));
            return null;
        }
        Main main = tx.execute(s -> jdbc.query(
            "SELECT id, shopify_location_id, shopify_sync_status FROM locations WHERE tenant_id = ? AND is_fulfillment = true",
            rs -> rs.next() ? new Main(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)) : null, tenantId));

        String storeSkip = store == null ? MainReconcileRules.STORE_NO_STORE
            : (main == null || main.gid() == null || !"linked".equals(main.syncStatus())) ? MainReconcileRules.STORE_MAIN_NOT_LINKED
            : holdSkip(tenantId);
        if (storeSkip != null && recentStoreSkip(tenantId)) {
            // At most one store-level skipped run row per store per store-skip-row-minutes: take what was queued off
            // the queue, write nothing else (the shopify_location_inactive alert is the merchant's warning).
            tx.executeWithoutResult(s -> clearQueue(tenantId, variantIds,
                jdbc.queryForObject("SELECT now()", Timestamp.class)));
            return null;
        }

        boolean write = store != null && writeEnabled(store.shopDomain());
        UUID runId = tx.execute(s -> jdbc.queryForObject(
            "INSERT INTO main_reconcile_runs (tenant_id, kind, mode, location_id, shopify_location_id, sweep_attempt) " +
            "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
            UUID.class, tenantId, kind, write ? "write" : "report_only", main == null ? null : main.id(), main == null ? null : main.gid(),
            sweepAttempt == null ? null : sweepAttempt.shortValue()));
        Timestamp startedAt = tx.execute(s -> jdbc.queryForObject(
            "SELECT started_at FROM main_reconcile_runs WHERE id = ? AND tenant_id = ?", Timestamp.class, runId, tenantId));

        if (storeSkip != null) {
            finishSkipped(tenantId, runId, storeSkip, variantIds, startedAt);
            return runId;
        }

        try {
            String token = tokenProvider.getValidToken(store.id());
            Map<UUID, String> items = new LinkedHashMap<>();     // variant → inventory item gid (null = unlinked)
            Map<String, Level> levels = new HashMap<>();
            Set<String> readItems = new HashSet<>();

            if ("sweep".equals(kind)) {
                String cursor = null;
                do {
                    ShopifyGateway.MainLevelsPage page = shopify.fetchMainLevelsPage(store.shopDomain(), token, main.gid(), cursor);
                    for (ShopifyGateway.MainLevel l : page.levels()) levels.put(l.inventoryItemGid(), level(l));
                    cursor = page.nextCursor();
                } while (cursor != null);
                Set<UUID> ids = new LinkedHashSet<>(variantsForItems(tenantId, levels.keySet()));
                ids.addAll(tracedVariants(tenantId, main));
                items.putAll(resolveItems(tenantId, ids, store, token));
                readItems.addAll(items.values().stream().filter(Objects::nonNull).toList());   // a sweep reads them all
            } else {
                items.putAll(resolveItems(tenantId, variantIds, store, token));
                List<String> gids = items.values().stream().filter(Objects::nonNull).distinct().toList();
                if (!gids.isEmpty()) {
                    for (ShopifyGateway.MainLevel l : shopify.fetchMainLevels(store.shopDomain(), token, main.gid(), gids)) {
                        levels.put(l.inventoryItemGid(), level(l));
                        readItems.add(l.inventoryItemGid());
                    }
                }
            }
            Timestamp readAt = tx.execute(s -> jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class));
            // S3a interim guard: a write store holding a Shopify-native exchange replacement writes nothing this run.
            boolean exchangeHold = write && Boolean.TRUE.equals(tx.execute(s -> jdbc.queryForObject(
                MainReconcileRules.EXCHANGE_HOLD_SQL, Boolean.class, tenantId)));
            if (exchangeHold) {
                log.info("Main reconcile run {} tenant={}: no writes — {}", runId, tenantId,
                    MainReconcileRules.SHOPIFY_EXCHANGE_IN_CUSTODY);
            }
            List<MainReconcileWriter.Candidate> candidates = compute(tenantId, runId, kind, main, items, levels,
                readItems, readAt, startedAt, write, exchangeHold, tryLock, elsewhereFor(store.shopDomain()));
            if (candidates == null) return runId;   // tenant busy: run skipped, nothing cleared, nothing written
            if (write && !exchangeHold) {
                // The big-change brake: weighed after the compute committed, before any write.
                int ownOnHand = 0;
                for (Level l : levels.values()) ownOnHand += Math.max(0, MainReconcileRules.comparedOnHand(l.onHand(), l.damaged()));
                MainReconcileBrake.Decision brake = new MainReconcileBrake(jdbc, tx, brakeUnits, brakePercent,
                    brakeRealertHours, confirmAfterMinutes).evaluate(tenantId, runId, "sweep".equals(kind), candidates, ownOnHand, readAt);
                if (brake.held()) {
                    log.warn("Main reconcile run {} tenant={} shop={}: {} — confirmed differences +{} / -{} units over the " +
                             "limit {} (Shopify on_hand at Main {}); no reconcile writes this run (Part 1 still sent)",
                        runId, tenantId, store.shopDomain(), MainReconcileBrake.LARGE_CHANGE_HELD, brake.unitsUp(),
                        brake.unitsDown(), brake.limit(), brake.onHand());
                }
                // After the compute transaction committed — no DB transaction is open during a Shopify call.
                MainReconcileWriter writer = new MainReconcileWriter(jdbc, tx, shopify, this::enabled);
                MainReconcileWriter.Main m = new MainReconcileWriter.Main(main.id(), main.gid());
                MainReconcileWriter.Outcome p1 = writer.sendPart1(tenantId, store.shopDomain(), token, m);   // never braked
                int attempted = p1.attempted(), applied = p1.applied();
                if (!brake.held()) {
                    for (MainReconcileWriter.Candidate c : candidates) {
                        if (!enabled()) break;
                        attempted++;
                        if (writer.write(tenantId, runId, store.shopDomain(), token, m, c)) applied++;
                    }
                }
                int a = attempted, ap = applied;
                tx.executeWithoutResult(s -> jdbc.update(
                    "UPDATE main_reconcile_runs SET writes_attempted = ?, writes_applied = ? WHERE id = ? AND tenant_id = ?",
                    a, ap, runId, tenantId));
                if (brake.alert()) alertHeld(tenantId, store.shopDomain(), brake);
            }
        } catch (RuntimeException e) {
            log.warn("Main reconcile run {} tenant={} failed: {}", runId, tenantId, e.toString());
            String msg = String.valueOf(e.getMessage());
            tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE main_reconcile_runs SET status = 'failed', finished_at = now(), error = ? " +
                "WHERE id = ? AND tenant_id = ? AND status = 'running'",
                e.getClass().getSimpleName() + ": " + (msg.length() > 500 ? msg.substring(0, 500) : msg), runId, tenantId));
        }
        return runId;
    }

    private boolean recentStoreSkip(UUID tenantId) {
        // A brake-held run is not a store-level skip: it must not hide one.
        return Boolean.TRUE.equals(tx.execute(s -> jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM main_reconcile_runs WHERE tenant_id = ? AND status = 'skipped' " +
            "  AND skip_reason NOT IN ('" + MainReconcileBrake.LARGE_CHANGE_HELD + "', '" + TENANT_BUSY + "') " +
            "  AND started_at > now() - make_interval(mins => ?))", Boolean.class, tenantId, storeSkipRowMinutes)));
    }

    /** The operators' email for a held store (MainReconcileAlerter; outside every transaction). */
    private void alertHeld(UUID tenantId, String shop, MainReconcileBrake.Decision d) {
        StringBuilder rows = new StringBuilder();
        for (MainReconcileBrake.Line l : d.top()) {
            rows.append("<tr><td>").append(html(l.sku() == null ? "—" : l.sku())).append("</td><td>").append(html(l.title()))
                .append("</td><td style=\"text-align:right\">").append(l.delta() > 0 ? "+" : "").append(l.delta())
                .append("</td><td>").append(l.shopifyOnHand() == null ? "" : "Shopify " + l.shopifyOnHand() + " → Traced " + l.target())
                .append("</td></tr>");
        }
        String subject = "Traced: Main reconcile held a large change — " + shop;
        String body = "<p>Main reconcile did <b>not</b> write to Shopify's Traced Main location for <b>" + html(shop) +
            "</b> (tenant " + tenantId + "): its confirmed differences would move <b>+" + d.unitsUp() + " / -" + d.unitsDown() +
            "</b> units (" + (d.unitsUp() + d.unitsDown()) + " in total), over the limit of " + d.limit() + " (max(" + brakeUnits +
            " units, " + brakePercent + "% of Shopify's on_hand at Main = " + d.onHand() + ")).</p>" +
            "<p>Nothing is written for this store until the differences are back under the limit (Part 1 subtracts still go " +
            "out). To keep it report-only for good, add it to TRACED_MAIN_RECONCILE_WRITE_EXCLUDE.</p>" +
            "<p>Top " + d.top().size() + " variants:</p><table border=\"1\" cellpadding=\"4\" cellspacing=\"0\">" +
            "<tr><th>SKU</th><th>Product</th><th>Change</th><th></th></tr>" + rows + "</table>" +
            "<p>Not alerted again for this store until it is back under the limit or " + brakeRealertHours + " h have passed.</p>";
        if (alerter == null) {
            log.error("Main reconcile ALERT (no alerter): {}", subject);
            return;
        }
        try {
            alerter.alert(subject, body);
        } catch (RuntimeException e) {
            log.error("Main reconcile: large-change alert for {} failed: {}", shop, e.toString());
        }
    }

    private static String html(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ── retention ───────────────────────────────────────────────────────────────────────────────────────────────

    private static final int PURGE_RUNS_PER_TX = 20;

    /**
     * Deletes this tenant's runs older than retention-days and their diffs, a few runs per transaction (short
     * transactions — a sweep's diffs can be thousands of rows). Part 1 claims and the variant state are never deleted
     * (neither has an FK to a run). Returns the number of runs deleted.
     */
    public int purgeOld(UUID tenantId) {
        requireTenant(tenantId);
        int total = 0;
        while (true) {
            Integer n = tx.execute(s -> {
                List<UUID> ids = jdbc.queryForList(
                    "SELECT id FROM main_reconcile_runs WHERE tenant_id = ? AND started_at < now() - make_interval(days => ?) " +
                    "ORDER BY started_at LIMIT ?", UUID.class, tenantId, retentionDays, PURGE_RUNS_PER_TX);
                if (ids.isEmpty()) return 0;
                String arr = uuidArray(ids);
                jdbc.update("DELETE FROM main_reconcile_diffs WHERE tenant_id = ? AND run_id = ANY(CAST(? AS uuid[]))", tenantId, arr);
                return jdbc.update("DELETE FROM main_reconcile_runs WHERE tenant_id = ? AND id = ANY(CAST(? AS uuid[]))", tenantId, arr);
            });
            if (n == null || n == 0) return total;
            total += n;
        }
    }

    private String holdSkip(UUID tenantId) {
        IncrementRecoveryRules.SetupProblem hold = tx.execute(s -> IncrementRecoveryRules.holdReason(jdbc, tenantId));
        if (hold == null) return null;
        return switch (hold) {
            case NEEDS_REAUTH      -> MainReconcileRules.STORE_NEEDS_REAUTH;
            case LOCATION_DELETED  -> MainReconcileRules.STORE_LOCATION_DELETED;
            default                -> MainReconcileRules.STORE_LOCATION_INACTIVE;
        };
    }

    private void finishSkipped(UUID tenantId, UUID runId, String reason, List<UUID> variantIds, Timestamp startedAt) {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE main_reconcile_runs SET status = 'skipped', skip_reason = ?, finished_at = now() " +
                        "WHERE id = ? AND tenant_id = ?", reason, runId, tenantId);
            clearQueue(tenantId, variantIds, startedAt);
        });
    }

    /**
     * Variants queued before this run started are taken off the queue (anything touched since stays queued).
     * 2026-11-15: rows are locked in ascending variant_id ({@link #VARIANT_ORDER} — ORDER BY … FOR UPDATE locks after
     * the sort), CLEAR_BATCH at a time, each batch its own transaction when called outside one — never one long
     * multi-row UPDATE in heap order (the prod deadlocks against MainReconcileQueue's mark).
     */
    private void clearQueue(UUID tenantId, List<UUID> variantIds, Timestamp startedAt) {
        if (variantIds == null) {
            while (true) {
                Integer n = tx.execute(st -> jdbc.update(
                    "WITH c AS (SELECT variant_id FROM main_reconcile_variant_state WHERE tenant_id = ? " +
                    "             AND pending_since IS NOT NULL AND pending_touched_at <= ? " +
                    "           ORDER BY variant_id LIMIT ? FOR UPDATE) " +
                    "UPDATE main_reconcile_variant_state s SET pending_since = NULL, pending_touched_at = NULL, pending_source = NULL " +
                    "FROM c WHERE s.tenant_id = ? AND s.variant_id = c.variant_id",
                    tenantId, startedAt, WRITE_BATCH, tenantId));
                if (n == null || n < WRITE_BATCH) return;
            }
        }
        List<UUID> sorted = new ArrayList<>(variantIds);
        sorted.sort(VARIANT_ORDER);
        for (int i = 0; i < sorted.size(); i += WRITE_BATCH) {
            String arr = uuidArray(sorted.subList(i, Math.min(sorted.size(), i + WRITE_BATCH)));
            tx.executeWithoutResult(st -> jdbc.update(
                "WITH c AS (SELECT variant_id FROM main_reconcile_variant_state WHERE tenant_id = ? " +
                "             AND variant_id = ANY(CAST(? AS uuid[])) AND pending_touched_at <= ? " +
                "           ORDER BY variant_id FOR UPDATE) " +
                "UPDATE main_reconcile_variant_state s SET pending_since = NULL, pending_touched_at = NULL, pending_source = NULL " +
                "FROM c WHERE s.tenant_id = ? AND s.variant_id = c.variant_id",
                tenantId, arr, startedAt, tenantId));
        }
    }

    private static Level level(ShopifyGateway.MainLevel l) {
        return new Level(l.stocked(), l.onHand(), l.available(), l.committed(), l.damaged());
    }

    /** Fixture variants of a simulated (review) tenant are left out, as the seed does. */
    private static final String REAL_VARIANT_SQL =
        " AND NOT (EXISTS (SELECT 1 FROM tenant_courier_simulation sim WHERE sim.tenant_id = v.tenant_id)" +
        "          AND v.external_id NOT LIKE 'gid://shopify/%')";

    private List<UUID> variantsForItems(UUID tenantId, Collection<String> itemGids) {
        if (itemGids.isEmpty()) return List.of();
        return tx.execute(s -> jdbc.queryForList(
            "SELECT v.id FROM variants v WHERE v.tenant_id = ? AND v.shopify_inventory_item_id = ANY(CAST(? AS text[]))" +
            REAL_VARIANT_SQL, UUID.class, tenantId, textArray(itemGids)));
    }

    private List<UUID> tracedVariants(UUID tenantId, Main main) {
        return tx.execute(s -> named.queryForList(MainReconcileRules.TRACED_VARIANTS_SQL,
            new MapSqlParameterSource("t", tenantId).addValue("main", main.id()), UUID.class));
    }

    /** variant → item gid: stored, else read through nodes(ids:) and written back (InventoryItemIdService). */
    private Map<UUID, String> resolveItems(UUID tenantId, Collection<UUID> variantIds, StoreRepository.Store store, String token) {
        Map<UUID, String> out = new LinkedHashMap<>();
        if (variantIds.isEmpty()) return out;
        List<Map<String, Object>> rows = tx.execute(s -> jdbc.queryForList(
            "SELECT v.id, v.external_id, v.shopify_inventory_item_id FROM variants v " +
            "WHERE v.tenant_id = ? AND v.id = ANY(CAST(? AS uuid[]))" + REAL_VARIANT_SQL,
            tenantId, uuidArray(variantIds)));
        List<InventoryItemIdService.VariantRef> refs = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            refs.add(new InventoryItemIdService.VariantRef((UUID) r.get("id"), (String) r.get("external_id"),
                (String) r.get("shopify_inventory_item_id")));
            out.put((UUID) r.get("id"), (String) r.get("shopify_inventory_item_id"));
        }
        boolean missing = refs.stream().anyMatch(r -> r.inventoryItemGid() == null || r.inventoryItemGid().isBlank());
        if (missing) {
            Map<UUID, String> resolved = itemIds.resolveAll(tenantId, refs, store.shopDomain(), token);
            resolved.forEach(out::put);
        }
        return out;
    }

    // ── the compute transaction ─────────────────────────────────────────────────────────────────────────────────

    private record State(Integer lastDelta, Timestamp deltaSince, Timestamp lastEventAt) {}

    private List<MainReconcileWriter.Candidate> compute(UUID tenantId, UUID runId, String kind, Main main,
                         Map<UUID, String> items, Map<String, Level> levels, Set<String> readItems, Timestamp readAt,
                         Timestamp startedAt, boolean write, boolean exchangeHold, boolean tryLock,
                         List<ElsewhereLocation> fe) {
        List<MainReconcileWriter.Candidate> candidates = new ArrayList<>();
        boolean sweep = "sweep".equals(kind);
        // Lock order (2026-11-15, prod deadlocks vs MainReconcileQueue): every writer of main_reconcile_variant_state
        // touches its rows in ascending variant_id — Postgres uuid order, i.e. the lowercase text order (Java's
        // UUID.compareTo is signed and differs).
        List<UUID> ids = new ArrayList<>(items.keySet());
        ids.sort(VARIANT_ORDER);

        // Phase A — under the tenant lock, the seed's (ShopifyInventoryReconcileService.acquireTenantLock): Part 1 only.
        // A queued run only TRIES the lock: held (a sweep / seed / activation) → this run is skipped, nothing cleared.
        ObjectNode[] part1Holder = new ObjectNode[1];
        boolean locked = Boolean.TRUE.equals(tx.execute(st -> {
            if (tryLock) {
                Boolean got = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(hashtext(?)::bigint)", Boolean.class,
                    tenantId.toString());
                if (!Boolean.TRUE.equals(got)) return false;
            } else {
                jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?)::bigint)", rs -> null, tenantId.toString());
            }
            preparePart1(tenantId, write);
            part1Holder[0] = part1(tenantId, runId, main, sweep ? null : ids, write, fe);
            return true;
        }));
        if (!locked) {
            tx.executeWithoutResult(st -> jdbc.update(
                "UPDATE main_reconcile_runs SET status = 'skipped', skip_reason = ?, finished_at = now() " +
                "WHERE id = ? AND tenant_id = ? AND status = 'running'", TENANT_BUSY, runId, tenantId));
            log.info("Main reconcile run {} tenant={}: {} — the tenant lock is held; variants stay queued", runId, tenantId, TENANT_BUSY);
            return null;
        }
        ObjectNode part1 = part1Holder[0];

        // The queue is cleared as before (variants touched before the run started), in its own short ordered transactions.
        clearQueue(tenantId, sweep ? null : ids, startedAt);

        Map<UUID, State> states = new HashMap<>();
        for (List<UUID> chunk : chunks(ids)) {
            tx.executeWithoutResult(st -> jdbc.query(
                "SELECT variant_id, last_delta, delta_since, last_event_at FROM main_reconcile_variant_state " +
                "WHERE tenant_id = ? AND variant_id = ANY(CAST(? AS uuid[]))",
                rs -> { states.put(rs.getObject(1, UUID.class), new State((Integer) rs.getObject(2),
                            rs.getTimestamp(3), rs.getTimestamp(4))); },
                tenantId, uuidArray(chunk)));
        }

        // Phase B — the evaluation: read-only, one short transaction per chunk, no lock held. Results kept in memory.
        Map<UUID, Object[]> diffRows = new HashMap<>();
        Map<UUID, Object[]> stateRows = new HashMap<>();
        {
            int checked = 0, inSync = 0, skipped = 0, differences = 0, confirmed = 0, up = 0, down = 0, damagedMismatch = 0;
            int feUntraced = 0, fePartly = 0;
            Map<String, Integer> byReason = new TreeMap<>();
            long confirmMillis = confirmAfterMinutes * 60_000L;
            // U1a fast path: does this tenant have any Keep-mode bazar at all? (one cheap read; no → nothing changes)
            boolean anyKeepBazar = Boolean.TRUE.equals(tx.execute(st -> jdbc.queryForObject(KEEP_BAZAR_EXISTS_SQL,
                Boolean.class, tenantId)));

            for (List<UUID> chunk : chunks(ids)) {
                Map<UUID, Integer> keepNet = new HashMap<>();
                if (anyKeepBazar) {
                    tx.executeWithoutResult(st -> jdbc.query(MainReconcileBrake.KEEP_BAZAR_NET_SQL,
                        rs -> { keepNet.put(rs.getObject(1, UUID.class), rs.getInt(2)); },
                        uuidArray(chunk), tenantId, tenantId, readAt));
                }
                MapSqlParameterSource params = new MapSqlParameterSource("t", tenantId).addValue("main", main.id())
                    .addValue("mainGid", main.gid()).addValue("mainNum", main.numeric()).addValue("ids", uuidArray(chunk))
                    .addValue("cancelWindowMinutes", cancelledFulfillmentWindowMinutes)
                    .addValue("settle", write && !exchangeHold).addValue("holdMinutes", ambiguousHoldMinutes);
                if (!fe.isEmpty()) {
                    params.addValue("feLocs", textArray(fe.stream().map(ElsewhereLocation::locationNum).toList()))
                        .addValue("feSince", textArray(fe.stream().map(e -> e.since().toString()).toList()))
                        .addValue("feMinSince", Timestamp.from(fe.stream().map(ElsewhereLocation::since)
                            .min(Comparator.naturalOrder()).orElseThrow()));
                }
                // Not opted in: the unchanged EVALUATE_SQL (no E columns — read as 0). Opted in: the E variant.
                String sql = fe.isEmpty() ? MainReconcileRules.EVALUATE_SQL : MainReconcileRules.EVALUATE_ELSEWHERE_SQL;
                List<Map<String, Object>> rows = tx.execute(st -> named.queryForList(sql, params));
                for (Map<String, Object> r : rows) {
                    checked++;
                    UUID variantId = (UUID) r.get("variant_id");
                    String item = items.get(variantId);
                    int custody   = num(r, "custody_at_main");
                    int away      = num(r, "away_counted");
                    int fulfilled = num(r, "fulfilled_from_main");
                    int owed      = num(r, "part1_owed");
                    int tDamaged  = num(r, "traced_damaged");
                    Level lv = item == null ? null : levels.getOrDefault(item, Level.UNSTOCKED);
                    // Fix 2: shipped pieces of lines Shopify still shows unfulfilled, capped at Shopify's committed at Main.
                    int unfulfilledRaw = num(r, "unfulfilled_shipped_raw");
                    int unfulfilled = lv == null ? unfulfilledRaw : Math.min(unfulfilledRaw, Math.max(0, lv.committed()));
                    String noteCap = unfulfilled < unfulfilledRaw ? MainReconcileRules.NOTE_UNFULFILLED_CAPPED : null;
                    String note = noteCap;
                    int unpicked  = num(r, "fulfilled_unpicked");
                    int elsewhereN = num(r, "fulfilled_elsewhere_unshipped");
                    feUntraced += num(r, "elsewhere_untraced_lines");
                    fePartly   += num(r, "elsewhere_partly_lines");
                    int rawTarget = rawTarget(r, unfulfilled);
                    int target    = Math.max(0, rawTarget);
                    if (rawTarget < 0) {
                        note = note == null ? MainReconcileRules.NOTE_TARGET_FLOORED
                            : note + "," + MainReconcileRules.NOTE_TARGET_FLOORED;
                    }

                    String skip = item == null ? MainReconcileRules.NOT_LINKED
                        : !readItems.contains(item) ? MainReconcileRules.SHOPIFY_UNREAD
                        : flag(r, "reconcile_write_in_flight") ? MainReconcileRules.RECONCILE_WRITE_IN_FLIGHT
                        : flag(r, "part1_in_flight") ? MainReconcileRules.PART1_IN_FLIGHT
                        : flag(r, "arrival_revisit_pending") ? MainReconcileRules.ARRIVAL_REVISIT_PENDING
                        : flag(r, "claim_in_flight") ? MainReconcileRules.CLAIM_IN_FLIGHT
                        : flag(r, "claim_ambiguous") ? MainReconcileRules.CLAIM_AMBIGUOUS
                        : flag(r, "stock_take_sync_in_flight") ? MainReconcileRules.STOCK_TAKE_SYNC_IN_FLIGHT
                        : flag(r, "transfer_sync_in_flight") ? MainReconcileRules.TRANSFER_SYNC_IN_FLIGHT
                        : flag(r, "plan_hold_sync_in_flight") ? MainReconcileRules.PLAN_HOLD_SYNC_IN_FLIGHT
                        : flag(r, "fulfillment_unreadable") ? MainReconcileRules.FULFILLMENT_UNREADABLE
                        : flag(r, "fulfillment_pending") ? MainReconcileRules.FULFILLMENT_PENDING
                        : flag(r, "fulfillment_cancelled") ? MainReconcileRules.FULFILLMENT_CANCELLED
                        : (!lv.stocked() && target > 0) ? MainReconcileRules.NOT_ACTIVATED_AT_MAIN
                        : null;

                    Integer onHand = lv == null || MainReconcileRules.SHOPIFY_UNREAD.equals(skip) ? null : lv.onHand();
                    // The base is on_hand − damaged (MainReconcileRules.comparedOnHand); the report keeps the raw on_hand.
                    Integer base = onHand == null ? null : MainReconcileRules.comparedOnHand(onHand, lv.damaged());
                    Integer delta = base == null ? null : target - base;
                    if (skip == null && exchangeHold && delta != null && delta != 0) {
                        skip = MainReconcileRules.SHOPIFY_EXCHANGE_IN_CUSTODY;   // recorded, never confirmed or written
                    }
                    State prev = states.get(variantId);
                    String status;
                    Integer chainDelta = delta;   // what the two-run chain remembers (U1a: the unexplained remainder)
                    Timestamp deltaSince = null;
                    Timestamp recheckAt = null;

                    if (skip != null) {
                        skipped++;
                        byReason.merge(skip, 1, Integer::sum);
                        status = "skipped";   // delta still recorded for the report; never confirmed
                    } else if (delta == 0) {
                        inSync++;
                        status = (lv.damaged() != tDamaged) ? "damaged_only" : null;
                        if (status != null) damagedMismatch++;
                    } else {
                        differences++;
                        if (lv.damaged() != tDamaged) damagedMismatch++;
                        // U1a fast path: the part Keep-bazar piece changes explain needs no two-run wait; the two-run
                        // chain runs on the unexplained REMAINDER only (so a size that keeps selling still drops).
                        int fast = MainReconcileBrake.explained(delta, keepNet.getOrDefault(variantId, 0));
                        int rest = delta - Integer.signum(delta) * fast;
                        chainDelta = rest;
                        boolean sameChain = rest != 0 && prev != null && prev.lastDelta() != null
                            && prev.lastDelta().equals(rest) && prev.deltaSince() != null
                            && (prev.lastEventAt() == null || prev.lastEventAt().before(prev.deltaSince()));
                        deltaSince = rest == 0 ? null : sameChain ? prev.deltaSince() : readAt;
                        boolean restConfirmed = sameChain && readAt.getTime() - prev.deltaSince().getTime() >= confirmMillis;
                        int toWrite = restConfirmed ? delta : Integer.signum(delta) * fast;
                        if (toWrite != 0) {
                            status = "confirmed";
                            confirmed++;
                            if (fast > 0) note = note == null ? MainReconcileRules.NOTE_KEEP_BAZAR_FAST
                                : note + "," + MainReconcileRules.NOTE_KEEP_BAZAR_FAST;
                            if (toWrite > 0) up += toWrite; else down += -toWrite;
                            if (write) candidates.add(new MainReconcileWriter.Candidate(variantId, item, onHand,
                                lv.damaged(), base + toWrite, custody, away, fulfilled, unpicked, elsewhereN, owed, unfulfilled, toWrite,
                                longs(r.get("settle_claims")), uuids(r.get("settle_part1")), uuids(r.get("settle_writes")),
                                toWrite != delta));
                        } else {
                            status = "unconfirmed";
                        }
                        if (rest != 0 && !restConfirmed) {
                            recheckAt = new Timestamp(deltaSince.getTime() + confirmMillis - debounceSeconds * 1000L + 1000L);
                        }
                    }

                    if (status != null) {
                        diffRows.put(variantId, new Object[]{tenantId, runId, variantId, status, skip, custody, away, fulfilled, owed, target, onHand,
                            lv == null || onHand == null ? null : lv.available(), lv == null || onHand == null ? null : lv.committed(),
                            lv == null || onHand == null ? null : lv.damaged(), tDamaged, delta, deltaSince,
                            unfulfilled, unfulfilledRaw, note, unpicked, elsewhereN});
                    }
                    Integer keepDelta = skip != null ? null : chainDelta;
                    stateRows.put(variantId, new Object[]{tenantId, variantId, readAt, runId, keepDelta, deltaSince,
                        recheckAt, recheckAt, recheckAt});
                }
            }

            // Phase C — the results, WRITE_BATCH variants per transaction, ascending variant_id (the lock order).
            List<UUID> written = new ArrayList<>(stateRows.keySet());
            written.sort(VARIANT_ORDER);
            for (int i = 0; i < written.size(); i += WRITE_BATCH) {
                List<UUID> batch = written.subList(i, Math.min(written.size(), i + WRITE_BATCH));
                tx.executeWithoutResult(st -> {
                    for (UUID v : batch) {
                        Object[] d = diffRows.get(v);
                        if (d != null) jdbc.update(INSERT_DIFF_SQL, d);
                        jdbc.update(UPSERT_STATE_SQL, stateRows.get(v));
                    }
                });
            }

            ObjectNode reasons = mapper.createObjectNode();
            byReason.forEach(reasons::put);
            if (!fe.isEmpty()) {
                // Opted-in stores only (absent elsewhere): E lines the target does NOT subtract, so phantom stock can
                // be traced — u5 (the waybill moved without a Traced pick) and the partly shipped order.
                part1.put(MainReconcileRules.SUMMARY_ELSEWHERE_SHIPPED_UNTRACED, feUntraced);
                part1.put(MainReconcileRules.SUMMARY_ELSEWHERE_PARTLY_SHIPPED, fePartly);
            }
            final int fChecked = checked, fInSync = inSync, fSkipped = skipped, fDiff = differences, fConf = confirmed,
                fUp = up, fDown = down, fDmg = damagedMismatch;
            tx.executeWithoutResult(st -> jdbc.update("UPDATE main_reconcile_runs SET status = 'completed', shopify_read_at = ?, finished_at = now(), " +
                "variants_checked = ?, variants_in_sync = ?, variants_skipped = ?, differences = ?, confirmed = ?, " +
                "confirmed_units_up = ?, confirmed_units_down = ?, damaged_mismatches = ?, skipped_by_reason = ?::jsonb, " +
                "part1_summary = ?::jsonb WHERE id = ? AND tenant_id = ?",
                readAt, fChecked, fInSync, fSkipped, fDiff, fConf, fUp, fDown, fDmg,
                reasons.toString(), part1.toString(), runId, tenantId));
        }
        return candidates;
    }

    /**
     * Under the run's lock, before Part 1 and the target: (fix 1) report_only claims from fulfillments before the
     * cutoff → 'ignored_pre_cutoff' (kept, never owed, never sent); in a write store, a claim left 'pending' for
     * pending-stale-minutes → 'failed_ambiguous' (never re-sent), and report_only claims at/after the cutoff → 'queued'.
     */
    private void preparePart1(UUID tenantId, boolean write) {
        if (part1Since != null) {
            jdbc.update("UPDATE main_reconcile_part1_claims SET status = 'ignored_pre_cutoff', reason = 'pre_cutoff', " +
                        "  updated_at = now() WHERE tenant_id = ? AND status = 'report_only' " +
                        "  AND COALESCE(fulfillment_created_at, created_at) < ?", tenantId, Timestamp.from(part1Since));
        }
        if (write) {
            jdbc.update("UPDATE main_reconcile_part1_claims SET status = 'failed_ambiguous', " +
                        "  error = 'pending with no recorded outcome — not re-sent', updated_at = now() " +
                        "WHERE tenant_id = ? AND status = 'pending' AND send_started_at < now() - make_interval(mins => ?)",
                        tenantId, pendingStaleMinutes);
            jdbc.update("UPDATE main_reconcile_part1_claims SET status = 'queued', updated_at = now() " +
                        "WHERE tenant_id = ? AND status = 'report_only'", tenantId);
        }
    }

    private static List<Long> longs(Object arr) {
        List<Long> out = new ArrayList<>();
        try {
            if (arr instanceof java.sql.Array a) for (Object o : (Object[]) a.getArray()) if (o != null) out.add(((Number) o).longValue());
        } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
        return out;
    }

    private static List<UUID> uuids(Object arr) {
        List<UUID> out = new ArrayList<>();
        try {
            if (arr instanceof java.sql.Array a) for (Object o : (Object[]) a.getArray()) if (o != null) out.add((UUID) o);
        } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
        return out;
    }

    // ── Part 1 (report-only claims) ─────────────────────────────────────────────────────────────────────────────

    private record P1Line(UUID orderId, boolean orderCancelled, UUID variantId, String fulfillmentId, String lineItemId,
                          String status, String location, int qty, Timestamp createdAt) {
        boolean preCutoff(java.time.Instant since) {
            return since != null && (createdAt == null || createdAt.toInstant().isBefore(since));
        }
    }

    /** The line is at an opted-in elsewhere location and its fulfillment was created at/after that location's since. */
    private static boolean coveredByTarget(P1Line l, List<ElsewhereLocation> fe) {
        if (fe.isEmpty() || l.createdAt() == null || l.location() == null) return false;
        for (ElsewhereLocation e : fe) {
            if (e.locationNum().equals(l.location()) && !l.createdAt().toInstant().isBefore(e.since())) return true;
        }
        return false;
    }

    private ObjectNode part1(UUID tenantId, UUID runId, Main main, List<UUID> variantIds, boolean write,
                             List<ElsewhereLocation> fe) {
        Map<String, Integer> outcomes = new TreeMap<>();
        int units = 0;
        // Disk IO fix (2026-11-22): an order's raw is read only when the order changed since the last run (part1Lines).
        MainReconcilePart1Lines.Result extracted = part1Lines.lines(tenantId, main.numeric(), part1WindowDays, variantIds);
        List<P1Line> lines = new ArrayList<>(extracted.lines().size());
        for (MainReconcilePart1Lines.Row r : extracted.lines()) {
            lines.add(new P1Line(r.orderId(), r.orderCancelled(), r.variantId(), r.fulfillmentId(), r.lineItemId(),
                r.status(), r.location(), r.qty(), r.createdAt()));
        }

        Map<List<UUID>, List<P1Line>> groups = new LinkedHashMap<>();
        for (P1Line l : lines) {
            if (l.variantId() == null) { outcomes.merge(MainReconcileRules.P1_UNLINKED_VARIANT, 1, Integer::sum); continue; }
            groups.computeIfAbsent(List.of(l.orderId(), l.variantId()), k -> new ArrayList<>()).add(l);
        }
        if (!groups.isEmpty()) {
            List<UUID> orderIds = new ArrayList<>(), vIds = new ArrayList<>();
            groups.keySet().forEach(k -> { orderIds.add(k.get(0)); vIds.add(k.get(1)); });
            Map<List<UUID>, Map<String, Object>> agg = new HashMap<>();
            for (Map<String, Object> g : named.queryForList(MainReconcileRules.PART1_GROUPS_SQL,
                    new MapSqlParameterSource("t", tenantId).addValue("mainNum", main.numeric())
                        .addValue("orderIds", uuidArray(orderIds)).addValue("variantIds", uuidArray(vIds)))) {
                agg.put(List.of((UUID) g.get("order_id"), (UUID) g.get("variant_id")), g);
            }
            Set<String> claimedKeys = new HashSet<>(jdbc.queryForList(
                "SELECT fulfillment_id || '|' || line_item_id FROM main_reconcile_part1_claims " +
                "WHERE tenant_id = ? AND order_id = ANY(CAST(? AS uuid[]))", String.class, tenantId, uuidArray(orderIds)));

            for (Map.Entry<List<UUID>, List<P1Line>> e : groups.entrySet()) {
                Map<String, Object> g = agg.get(e.getKey());
                if (g == null) continue;
                int fMain = num(g, "f_main"), left = num(g, "left_n"), inCustody = num(g, "in_custody"), claimed = num(g, "claimed");
                int availOther = left - Math.min(left, fMain) - claimed;
                for (P1Line l : e.getValue()) {
                    String outcome;
                    if (claimedKeys.contains(l.fulfillmentId() + "|" + l.lineItemId())) {
                        outcome = MainReconcileRules.P1_ALREADY_CLAIMED;
                    } else if (l.preCutoff(part1Since)) {
                        // Fix 1: before the cutoff — treated as already settled: no claim, not owed. Its shipped units
                        // are used up here so a later line of the same order can't claim them.
                        if ("success".equals(l.status())) availOther -= Math.min(Math.max(availOther, 0), l.qty());
                        outcome = MainReconcileRules.P1_PRE_CUTOFF;
                    } else if (coveredByTarget(l, fe)) {
                        // 2026-12-02: the target's fulfilled_elsewhere_unshipped took this line off Main at fulfillment
                        // — never claimed, never sent. Its shipped units are used up so a sibling line can't claim them.
                        if ("success".equals(l.status())) availOther -= Math.min(Math.max(availOther, 0), l.qty());
                        outcome = MainReconcileRules.P1_COVERED_BY_TARGET;
                    } else if (Set.of("cancelled", "error", "failure").contains(l.status())) {
                        outcome = MainReconcileRules.P1_FULFILLMENT_CANCELLED;
                    } else if (!"success".equals(l.status())) {
                        outcome = MainReconcileRules.P1_FULFILLMENT_PENDING;
                    } else if (availOther >= l.qty()) {
                        if (claim(tenantId, runId, main, l, l.qty(), write)) units += l.qty();
                        availOther -= l.qty();
                        outcome = MainReconcileRules.P1_WOULD_SUBTRACT;
                    } else if (inCustody > 0) {
                        outcome = MainReconcileRules.P1_WAITING;
                    } else if (availOther > 0) {
                        if (claim(tenantId, runId, main, l, availOther, write)) units += availOther;
                        availOther = 0;
                        outcome = MainReconcileRules.P1_WOULD_SUBTRACT;
                    } else if (l.orderCancelled()) {
                        outcome = MainReconcileRules.P1_CANCELLED_BEFORE_SHIPPING;
                    } else {
                        outcome = MainReconcileRules.P1_NOT_SHIPPED_BY_TRACED;
                    }
                    outcomes.merge(outcome, 1, Integer::sum);
                }
            }
        }
        int unreadable = extracted.unreadableOrders();
        ObjectNode out = mapper.createObjectNode();
        outcomes.forEach(out::put);
        out.put("new_claim_units", units);
        out.put("unreadable_orders", unreadable);
        return out;
    }

    /**
     * The claim (exactly once per fulfillment + line item — the UNIQUE key). Report-only store: 'report_only', never
     * sent; write store: 'queued' — MainReconcileWriter sends it once after this transaction commits.
     */
    private boolean claim(UUID tenantId, UUID runId, Main main, P1Line l, int qty, boolean write) {
        return jdbc.update(
            "INSERT INTO main_reconcile_part1_claims (tenant_id, order_id, variant_id, location_id, fulfillment_id, " +
            "  line_item_id, fulfilled_location_id, fulfilled_quantity, quantity, status, reason, run_id, fulfillment_created_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'shipped_by_traced_fulfilled_elsewhere', ?, ?) " +
            "ON CONFLICT (tenant_id, fulfillment_id, line_item_id) DO NOTHING",
            tenantId, l.orderId(), l.variantId(), main.id(), l.fulfillmentId(), l.lineItemId(), l.location(),
            l.qty(), qty, write ? "queued" : "report_only", runId, l.createdAt()) > 0;
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────

    private static int num(Map<String, Object> r, String k) {
        Object v = r.get(k);
        return v == null ? 0 : ((Number) v).intValue();
    }

    private static boolean flag(Map<String, Object> r, String k) { return Boolean.TRUE.equals(r.get(k)); }

    /** THE target formula of one evaluated row (before the floor at 0): {@code unfulfilled} is the shipped-but-unfulfilled
     *  term already capped at Shopify's committed at Main. Used by the run and by {@link #targetsFor}. */
    static int rawTarget(Map<String, Object> r, int unfulfilled) {
        return num(r, "custody_at_main") + num(r, "away_counted") - num(r, "fulfilled_from_main")
            - num(r, "fulfilled_unpicked") - num(r, "fulfilled_elsewhere_unshipped") + num(r, "part1_owed") + unfulfilled;
    }

    /** One variant's Main target as a run would compute it, and the in-flight flag that would skip it (null = none). */
    public record TargetRow(int target, String inFlight) {}

    /**
     * Variant remap guard (Part A, 2026-12-08) — READ ONLY. Traced's target at the Traced Main location for these
     * variants: the same EVALUATE query (the store's elsewhere opt-in included) and {@link #rawTarget} formula as a run,
     * with {@code :settle} off; nothing written, no run row, no queue touched. {@code committedByVariant}: Shopify's
     * committed at Main from the caller's fresh read (caps the unfulfilled term, as a run does). Caller: TenantContext
     * set to {@code tenantId}; no transaction open (each chunk reads in its own short one).
     */
    public Map<UUID, TargetRow> targetsFor(UUID tenantId, String shopDomain, UUID mainLocationId, String mainGid,
                                           Collection<UUID> variantIds, Map<UUID, Integer> committedByVariant) {
        requireTenant(tenantId);
        Main main = new Main(mainLocationId, mainGid, "linked");
        List<ElsewhereLocation> fe = elsewhereFor(shopDomain);
        List<UUID> ids = new ArrayList<>(variantIds);
        ids.sort(VARIANT_ORDER);
        Map<UUID, TargetRow> out = new LinkedHashMap<>();
        for (List<UUID> chunk : chunks(ids)) {
            MapSqlParameterSource params = new MapSqlParameterSource("t", tenantId).addValue("main", main.id())
                .addValue("mainGid", main.gid()).addValue("mainNum", main.numeric()).addValue("ids", uuidArray(chunk))
                .addValue("cancelWindowMinutes", cancelledFulfillmentWindowMinutes)
                .addValue("settle", false).addValue("holdMinutes", ambiguousHoldMinutes);
            if (!fe.isEmpty()) {
                params.addValue("feLocs", textArray(fe.stream().map(ElsewhereLocation::locationNum).toList()))
                    .addValue("feSince", textArray(fe.stream().map(e -> e.since().toString()).toList()))
                    .addValue("feMinSince", Timestamp.from(fe.stream().map(ElsewhereLocation::since)
                        .min(Comparator.naturalOrder()).orElseThrow()));
            }
            String sql = fe.isEmpty() ? MainReconcileRules.EVALUATE_SQL : MainReconcileRules.EVALUATE_ELSEWHERE_SQL;
            List<Map<String, Object>> rows = tx.execute(st -> named.queryForList(sql, params));
            for (Map<String, Object> r : rows) {
                UUID variantId = (UUID) r.get("variant_id");
                Integer committed = committedByVariant.get(variantId);
                int unfulfilledRaw = num(r, "unfulfilled_shipped_raw");
                int unfulfilled = committed == null ? unfulfilledRaw : Math.min(unfulfilledRaw, Math.max(0, committed));
                String inFlight = null;
                for (String k : List.of("reconcile_write_in_flight", "part1_in_flight", "arrival_revisit_pending",
                        "claim_in_flight", "claim_ambiguous", "stock_take_sync_in_flight", "transfer_sync_in_flight",
                        "plan_hold_sync_in_flight", "fulfillment_unreadable", "fulfillment_pending", "fulfillment_cancelled")) {
                    if (flag(r, k)) { inFlight = k; break; }
                }
                out.put(variantId, new TargetRow(Math.max(0, rawTarget(r, unfulfilled)), inFlight));
            }
        }
        return out;
    }

    private static List<List<UUID>> chunks(List<UUID> ids) {
        List<List<UUID>> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += EVAL_CHUNK) out.add(ids.subList(i, Math.min(ids.size(), i + EVAL_CHUNK)));
        return out;
    }

    static String uuidArray(Collection<UUID> ids) {
        StringJoiner j = new StringJoiner(",", "{", "}");
        for (UUID id : ids) j.add(id.toString());
        return j.toString();
    }

    static String textArray(Collection<String> values) {
        StringJoiner j = new StringJoiner(",", "{", "}");
        for (String v : values) j.add("\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"");
        return j.toString();
    }
}
