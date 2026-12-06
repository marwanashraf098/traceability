package com.traceability.admin.stock;

import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTimings;
import com.traceability.inventory.IncrementRecoveryRules;
import com.traceability.inventory.IncrementRecoveryRules.SetupProblem;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3c — one tenant's Shopify stock sync, read under that tenant on app_user + RLS (read-only transaction,
 * 5 s statement timeout). READ-ONLY and from stored data only: no Shopify call of any kind, no write.
 *
 * <p>Sources (the existing claim tables — never re-derived rules):
 * <ul>
 *   <li>per-unit / per-piece claims — {@code shopify_inventory_adjustments} (legacy backlog left out): failed
 *       (definite), ambiguous ({@code failed_ambiguous}, or failed with failure_class 'ambiguous' — never re-sent),
 *       waiting (queued / pending), gave up ({@link IncrementRecoveryRules#GAVE_UP_SQL});</li>
 *   <li>batch pushes — {@code transfer_shopify_syncs}, {@code plan_hold_shopify_syncs}, {@code stock_take_shopify_syncs}
 *       (failed / failed_ambiguous / waiting);</li>
 *   <li>held — {@link IncrementRecoveryRules#holdReason} (THE hold rule) and {@link IncrementRecoveryRules#setupProblem};</li>
 *   <li>locations — {@code locations.shopify_sync_status / shopify_location_state} (Traced writes only to the main
 *       warehouse, so only it must be linked; another location linked to an inactive / deleted Shopify location is
 *       listed too);</li>
 *   <li>drift — the latest COMPLETED Main reconcile sweep ({@code main_reconcile_runs} / {@code main_reconcile_diffs}):
 *       Traced's target vs the Shopify on-hand / available it read at that time. No sweep → drift not available.</li>
 * </ul>
 * Error texts are cut to {@link #ERROR_CHARS}; they come from Shopify / the gateway, never a customer field.
 */
@Service
public class StockSyncFacts {

    public static final int ERROR_CHARS = 160;
    public static final int SKU_LIMIT = 100;
    public static final int DRIFT_LIMIT = 200;

    private final JdbcTemplate jdbc;

    public StockSyncFacts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Bucket(long count, Instant oldestAt) {}

    public record LastError(String source, Instant at, String errorClass, String message) {}

    /** A sweep older than this is shown as stale (the drift may no longer be true). */
    public static final java.time.Duration DRIFT_STALE_AFTER = java.time.Duration.ofHours(24);

    /** at = when the sweep completed (finished_at, else started_at); stale = older than {@link #DRIFT_STALE_AFTER}. */
    public record Drift(Instant at, String mode, long variantsChecked, long differences, long confirmed, boolean stale) {}

    public record Summary(boolean storeConnected, String storeStatus, boolean syncEnabled, String hold, String setup,
                          Map<String, Bucket> adjustments, Map<String, Map<String, Bucket>> batches,
                          LastError lastError, boolean mainLinked, long locationProblems, Drift drift) {
        public long failing() {
            long n = adjustments.get("failed").count() + adjustments.get("ambiguous").count();
            for (Map<String, Bucket> b : batches.values()) n += b.get("failed").count() + b.get("ambiguous").count();
            return n;
        }

        public long ambiguous() {
            long n = adjustments.get("ambiguous").count();
            for (Map<String, Bucket> b : batches.values()) n += b.get("ambiguous").count();
            return n;
        }

        public long waiting() {
            long n = adjustments.get("waiting").count();
            for (Map<String, Bucket> b : batches.values()) n += b.get("waiting").count();
            return n;
        }
    }

    /** Where every batch table keeps its claims; stock-take pushes have no queued state of their own ('pending'). */
    static final Map<String, String> BATCH_TABLES = Map.of(
            "transfer", "transfer_shopify_syncs",
            "plan_hold", "plan_hold_shopify_syncs",
            "stock_take", "stock_take_shopify_syncs");

    static final String ADJ_BUCKETS_SQL = """
            SELECT
              count(*) FILTER (WHERE %1$s) AS failed_n,   min(created_at) FILTER (WHERE %1$s) AS failed_at,
              count(*) FILTER (WHERE %2$s) AS amb_n,      min(created_at) FILTER (WHERE %2$s) AS amb_at,
              count(*) FILTER (WHERE %3$s) AS wait_n,     min(created_at) FILTER (WHERE %3$s) AS wait_at,
              count(*) FILTER (WHERE %4$s) AS gave_n,     min(created_at) FILTER (WHERE %4$s) AS gave_at
              FROM shopify_inventory_adjustments sia
             WHERE sia.tenant_id = ? AND NOT sia.legacy""";

    /** Definite failures (re-sent automatically until the attempts run out). */
    static final String ADJ_FAILED = "(sia.status = 'failed' AND sia.failure_class IS DISTINCT FROM 'ambiguous')";
    /** May have landed in Shopify — never re-sent automatically. */
    static final String ADJ_AMBIGUOUS = "(sia.status = 'failed_ambiguous' OR (sia.status = 'failed' AND sia.failure_class = 'ambiguous'))";
    static final String ADJ_WAITING = "(sia.status IN ('queued', 'pending'))";

    @Transactional(readOnly = true)
    public Summary summary(UUID tenantId) {
        check(tenantId);
        List<Map<String, Object>> st = AdminTimings.time("stock.store", () -> jdbc.queryForList("""
                SELECT status::text AS status, shopify_inventory_sync_enabled FROM stores
                 WHERE tenant_id = ? AND status <> 'disconnected'
                 ORDER BY (status = 'connected') DESC, last_sync_at DESC NULLS LAST LIMIT 1""", tenantId));
        boolean connected = !st.isEmpty();
        String storeStatus = connected ? (String) st.get(0).get("status") : null;
        boolean enabled = connected && Boolean.TRUE.equals(st.get(0).get("shopify_inventory_sync_enabled"));
        SetupProblem hold = AdminTimings.time("stock.hold", () -> IncrementRecoveryRules.holdReason(jdbc, tenantId));
        SetupProblem setup = AdminTimings.time("stock.setup", () -> IncrementRecoveryRules.setupProblem(jdbc, tenantId));

        Map<String, Object> a = AdminTimings.time("stock.adjustments", () -> jdbc.queryForMap(ADJ_BUCKETS_SQL.formatted(ADJ_FAILED, ADJ_AMBIGUOUS, ADJ_WAITING,
                IncrementRecoveryRules.GAVE_UP_SQL), tenantId));
        Map<String, Bucket> adj = new LinkedHashMap<>();
        adj.put("failed", bucket(a, "failed"));
        adj.put("ambiguous", bucket(a, "amb"));
        adj.put("waiting", bucket(a, "wait"));
        adj.put("gaveUp", bucket(a, "gave"));

        Map<String, Map<String, Bucket>> batches = new LinkedHashMap<>();
        for (String k : List.of("transfer", "plan_hold", "stock_take")) {
            Map<String, Object> b = AdminTimings.time("stock.batches", () -> jdbc.queryForMap("""
                    SELECT count(*) FILTER (WHERE status = 'failed') AS failed_n,
                           min(created_at) FILTER (WHERE status = 'failed') AS failed_at,
                           count(*) FILTER (WHERE status = 'failed_ambiguous') AS amb_n,
                           min(created_at) FILTER (WHERE status = 'failed_ambiguous') AS amb_at,
                           count(*) FILTER (WHERE status IN ('queued', 'pending')) AS wait_n,
                           min(created_at) FILTER (WHERE status IN ('queued', 'pending')) AS wait_at
                      FROM %s WHERE tenant_id = ?""".formatted(BATCH_TABLES.get(k)), tenantId));
            Map<String, Bucket> m = new LinkedHashMap<>();
            m.put("failed", bucket(b, "failed"));
            m.put("ambiguous", bucket(b, "amb"));
            m.put("waiting", bucket(b, "wait"));
            batches.put(k, m);
        }

        List<LastError> errs = AdminTimings.time("stock.last_error", () -> jdbc.query("""
                SELECT * FROM (
                  (SELECT 'adjustment:' || sia.trigger_type AS source, COALESCE(sia.last_attempt_at, sia.created_at) AS at,
                          COALESCE(sia.failure_class, sia.status) AS cls, sia.error
                     FROM shopify_inventory_adjustments sia
                    WHERE sia.tenant_id = ? AND NOT sia.legacy AND sia.status IN ('failed', 'failed_ambiguous')
                    ORDER BY COALESCE(sia.last_attempt_at, sia.created_at) DESC LIMIT 1)
                  UNION ALL
                  (SELECT 'transfer', created_at, status, error FROM transfer_shopify_syncs
                    WHERE tenant_id = ? AND status IN ('failed', 'failed_ambiguous') ORDER BY created_at DESC LIMIT 1)
                  UNION ALL
                  (SELECT 'plan_hold', created_at, status, error FROM plan_hold_shopify_syncs
                    WHERE tenant_id = ? AND status IN ('failed', 'failed_ambiguous') ORDER BY created_at DESC LIMIT 1)
                  UNION ALL
                  (SELECT 'stock_take', created_at, status, error FROM stock_take_shopify_syncs
                    WHERE tenant_id = ? AND status IN ('failed', 'failed_ambiguous') ORDER BY created_at DESC LIMIT 1)
                ) e ORDER BY at DESC LIMIT 1""",
                (rs, i) -> new LastError(rs.getString("source"), ts(rs.getObject("at")), rs.getString("cls"),
                        cut(rs.getString("error"))),
                tenantId, tenantId, tenantId, tenantId));

        List<Map<String, Object>> locs = AdminTimings.time("stock.locations", () -> locations(tenantId));
        boolean mainLinked = locs.stream().anyMatch(l -> Boolean.TRUE.equals(l.get("isMain")) && Boolean.TRUE.equals(l.get("linked")));
        long problems = locs.stream().filter(l -> l.get("problem") != null).count();

        return new Summary(connected, storeStatus, enabled, hold == null ? null : hold.name(),
                setup == null ? null : setup.name(), adj, batches, errs.isEmpty() ? null : errs.get(0), mainLinked,
                problems, AdminTimings.time("stock.drift", () -> drift(tenantId)));
    }

    /** The drill-down: summary + failing SKUs + failing batch pushes + locations + drift rows. */
    @Transactional(readOnly = true)
    public Map<String, Object> detail(UUID tenantId) {
        Summary s = summary(tenantId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", s);

        // Failing SKUs: per-unit claims that failed / are ambiguous, plus the variants of failed / ambiguous batch
        // pushes (their deltas are keyed by variant id).
        out.put("failingSkus", jdbc.query("""
                WITH f AS (
                  SELECT sia.variant_id, sia.trigger_type AS source, sia.created_at,
                         COALESCE(sia.last_attempt_at, sia.created_at) AS at,
                         CASE WHEN %s THEN 'ambiguous' ELSE 'failed' END AS kind, sia.error
                    FROM shopify_inventory_adjustments sia
                   WHERE sia.tenant_id = ? AND NOT sia.legacy AND (%s OR %s)
                  UNION ALL
                  SELECT k.key::uuid, 'transfer', t.created_at, t.created_at,
                         CASE t.status WHEN 'failed_ambiguous' THEN 'ambiguous' ELSE 'failed' END, t.error
                    FROM transfer_shopify_syncs t, jsonb_each(t.deltas) k
                   WHERE t.tenant_id = ? AND t.status IN ('failed', 'failed_ambiguous')
                     AND k.key ~ '^[0-9a-f-]{36}$'
                  UNION ALL
                  SELECT k.key::uuid, 'plan_hold', p.created_at, p.created_at,
                         CASE p.status WHEN 'failed_ambiguous' THEN 'ambiguous' ELSE 'failed' END, p.error
                    FROM plan_hold_shopify_syncs p, jsonb_each(p.deltas) k
                   WHERE p.tenant_id = ? AND p.status IN ('failed', 'failed_ambiguous')
                     AND k.key ~ '^[0-9a-f-]{36}$'
                )
                SELECT f.variant_id, v.sku, v.title AS variant_title, pr.title AS product_title,
                       count(*) AS n, count(*) FILTER (WHERE f.kind = 'ambiguous') AS ambiguous,
                       min(f.created_at) AS oldest_at,
                       array_agg(DISTINCT f.source ORDER BY f.source) AS sources,
                       (array_agg(f.error ORDER BY f.at DESC) FILTER (WHERE f.error IS NOT NULL))[1] AS last_error
                  FROM f
                  LEFT JOIN variants v ON v.id = f.variant_id AND v.tenant_id = ?
                  LEFT JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = ?
                 GROUP BY f.variant_id, v.sku, v.title, pr.title
                 ORDER BY count(*) FILTER (WHERE f.kind = 'ambiguous') DESC, count(*) DESC, min(f.created_at)
                 LIMIT %d""".formatted(ADJ_AMBIGUOUS, ADJ_FAILED, ADJ_AMBIGUOUS, SKU_LIMIT),
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("variantId", rs.getObject("variant_id", UUID.class).toString());
                    m.put("sku", rs.getString("sku"));
                    m.put("variant", rs.getString("variant_title"));
                    m.put("product", rs.getString("product_title"));
                    m.put("count", rs.getLong("n"));
                    m.put("ambiguous", rs.getLong("ambiguous"));
                    m.put("oldestAt", iso(ts(rs.getObject("oldest_at"))));
                    java.sql.Array arr = rs.getArray("sources");
                    m.put("sources", arr == null ? List.of() : List.of((Object[]) arr.getArray()));
                    m.put("lastError", cut(rs.getString("last_error")));
                    return m;
                }, tenantId, tenantId, tenantId, tenantId, tenantId));

        List<Map<String, Object>> batchRows = new ArrayList<>();
        for (String k : List.of("transfer", "plan_hold", "stock_take")) {
            String attempts = k.equals("stock_take") ? "NULL::int" : "attempt_count";
            batchRows.addAll(jdbc.query("""
                    SELECT id, status, created_at, %s AS attempts, error FROM %s
                     WHERE tenant_id = ? AND status IN ('failed', 'failed_ambiguous')
                     ORDER BY created_at DESC LIMIT 25""".formatted(attempts, BATCH_TABLES.get(k)),
                    (rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("kind", k);
                        m.put("id", rs.getObject("id", UUID.class).toString());
                        m.put("status", rs.getString("status"));
                        m.put("createdAt", iso(ts(rs.getObject("created_at"))));
                        m.put("attempts", rs.getObject("attempts"));
                        m.put("error", cut(rs.getString("error")));
                        return m;
                    }, tenantId));
        }
        out.put("failingBatches", batchRows);
        out.put("locations", locations(tenantId));
        out.put("driftRows", s.drift() == null ? List.of() : driftRows(tenantId));
        return out;
    }

    List<Map<String, Object>> locations(UUID tenantId) {
        return jdbc.query("""
                SELECT id, name, is_fulfillment, shopify_location_id, shopify_sync_status::text AS sync_status,
                       shopify_location_state::text AS state, shopify_sync_error, shopify_sync_mode::text AS mode
                  FROM locations WHERE tenant_id = ? AND archived_at IS NULL
                 ORDER BY is_fulfillment DESC, name""",
                (rs, i) -> {
                    boolean main = rs.getBoolean("is_fulfillment");
                    boolean linked = "linked".equals(rs.getString("sync_status")) && rs.getString("shopify_location_id") != null;
                    String state = rs.getString("state");
                    String problem = null;
                    if (linked && ("inactive".equals(state) || "deleted".equals(state))) problem = "shopify_location_" + state;
                    else if (main && !linked) problem = "error".equals(rs.getString("sync_status")) ? "link_error" : "main_not_linked";
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class).toString());
                    m.put("name", rs.getString("name"));
                    m.put("isMain", main);
                    m.put("linked", linked);
                    m.put("syncStatus", rs.getString("sync_status"));
                    m.put("shopifyState", state);
                    m.put("mode", rs.getString("mode"));
                    m.put("syncError", cut(rs.getString("shopify_sync_error")));
                    m.put("problem", problem);
                    return m;
                }, tenantId);
    }

    /** The latest COMPLETED sweep (a variant run checks only a few variants — not a picture of the store). */
    static final String LATEST_SWEEP_SQL = """
            SELECT id, mode, COALESCE(finished_at, started_at) AS at, variants_checked, differences, confirmed
              FROM main_reconcile_runs
             WHERE tenant_id = ? AND kind = 'sweep' AND status = 'completed'
             ORDER BY started_at DESC, id DESC LIMIT 1""";

    Drift drift(UUID tenantId) {
        Instant staleBefore = Instant.now().minus(DRIFT_STALE_AFTER);
        List<Drift> d = jdbc.query(LATEST_SWEEP_SQL, (rs, i) -> {
            Instant at = ts(rs.getObject("at"));
            return new Drift(at, rs.getString("mode"), rs.getLong("variants_checked"), rs.getLong("differences"),
                    rs.getLong("confirmed"), at != null && at.isBefore(staleBefore));
        }, tenantId);
        return d.isEmpty() ? null : d.get(0);
    }

    List<Map<String, Object>> driftRows(UUID tenantId) {
        return jdbc.query("""
                WITH run AS (%s)
                SELECT d.variant_id, v.sku, v.title AS variant_title, pr.title AS product_title, d.status,
                       d.target, d.shopify_on_hand, d.shopify_available, d.shopify_damaged, d.traced_damaged, d.delta,
                       d.delta_since, d.skip_reason
                  FROM main_reconcile_diffs d JOIN run ON run.id = d.run_id
                  LEFT JOIN variants v ON v.id = d.variant_id AND v.tenant_id = ?
                  LEFT JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = ?
                 WHERE d.tenant_id = ? AND (COALESCE(d.delta, 0) <> 0 OR d.status IN ('confirmed', 'damaged_only'))
                 ORDER BY abs(COALESCE(d.delta, 0)) DESC, v.sku NULLS LAST
                 LIMIT %d""".formatted(LATEST_SWEEP_SQL, DRIFT_LIMIT),
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("variantId", rs.getObject("variant_id", UUID.class).toString());
                    m.put("sku", rs.getString("sku"));
                    m.put("variant", rs.getString("variant_title"));
                    m.put("product", rs.getString("product_title"));
                    m.put("status", rs.getString("status"));
                    m.put("traced", rs.getObject("target"));
                    m.put("shopifyOnHand", rs.getObject("shopify_on_hand"));
                    m.put("shopifyAvailable", rs.getObject("shopify_available"));
                    m.put("shopifyDamaged", rs.getObject("shopify_damaged"));
                    m.put("tracedDamaged", rs.getObject("traced_damaged"));
                    m.put("delta", rs.getObject("delta"));
                    m.put("since", iso(ts(rs.getObject("delta_since"))));
                    m.put("skipReason", rs.getString("skip_reason"));
                    return m;
                }, tenantId, tenantId, tenantId, tenantId);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────

    private void check(UUID tenantId) {
        if (!tenantId.equals(TenantContext.get())) throw new IllegalStateException("tenant context mismatch");
        jdbc.execute(AdminTenantLoop.STATEMENT_TIMEOUT_SQL);
    }

    private static Bucket bucket(Map<String, Object> m, String p) {
        Object n = m.get(p + "_n");
        return new Bucket(n == null ? 0 : ((Number) n).longValue(), ts(m.get(p + "_at")));
    }

    static String cut(String s) {
        if (s == null) return null;
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= ERROR_CHARS ? one : one.substring(0, ERROR_CHARS - 1) + "…";
    }

    static Instant ts(Object t) {
        if (t == null) return null;
        if (t instanceof Timestamp x) return x.toInstant();
        if (t instanceof OffsetDateTime x) return x.toInstant();
        if (t instanceof Instant x) return x;
        throw new IllegalStateException("unexpected timestamp type " + t.getClass().getSimpleName());
    }

    static String iso(Instant i) {
        return i == null ? null : i.toString();
    }
}
