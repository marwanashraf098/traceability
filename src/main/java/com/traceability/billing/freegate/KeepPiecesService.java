package com.traceability.billing.freegate;

import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.keep.PlanKeepService;
import com.traceability.inventory.ScanInputNormalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The keep picker (owner): Free plan gate step 3 and Settings › Billing. The ONE writer of
 * {@code billing_keep_piece_choices}, {@code billing_keep_choice_variants} and {@code billing_keep_choice_scans};
 * every rule it shows comes from {@link KeepPieceRules}. Progress is saved per action. Nothing here moves a piece —
 * holds are applied by the gate's confirm / default / re-apply, or by PlanKeep at a plan boundary.
 */
@Service
public class KeepPiecesService {

    private final JdbcTemplate jdbc;
    private final FreeGates gates;
    private final Entitlements entitlements;
    private final PlanKeepService planKeep;
    private final TransactionTemplate tx;

    public KeepPiecesService(JdbcTemplate jdbc, FreeGates gates, Entitlements entitlements, PlanKeepService planKeep,
                             PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.gates = gates;
        this.entitlements = entitlements;
        this.planKeep = planKeep;
        this.tx = new TransactionTemplate(txm);
    }

    public TransactionTemplate tx() { return tx; }

    /**
     * What the picker works towards: a paid plan gate's plan; the Free limit (on Free, or Free-gated); else the
     * upcoming boundary's plan.
     */
    public record Target(String planCode, long pieceLimit, String at, boolean onFree) {}

    public Target target(UUID tenantId) {
        FreeGates.Gate g = gates.current(tenantId);
        Entitlements.Effective eff = entitlements.effective(tenantId);
        if (g != null && g.paid()) {   // paid plan gate (2026-12-10): the limit of the plan it activated
            Integer p = gates.gateLimits(tenantId, g).pieces();
            if (p == null) throw new FreeGateException(FreeGateException.Code.NOTHING_TO_CHOOSE);
            return new Target(g.planCode(), p, g.hideAt().toString(), false);
        }
        if (g != null || Entitlements.SOURCE_FREE.equals(eff.source())) {
            Integer p = gates.freeLimits(tenantId).pieces();
            if (p == null) throw new FreeGateException(FreeGateException.Code.NOTHING_TO_CHOOSE);
            return new Target("free", p, g == null ? null : g.hideAt().toString(), true);
        }
        PlanKeepService.Boundary b = planKeep.upcoming(tenantId);
        if (b == null) throw new FreeGateException(FreeGateException.Code.NOTHING_TO_CHOOSE);
        Integer p = entitlements.forPlan(tenantId, b.planCode(), b.interval(), b.version()).limits().pieces();
        if (p == null) throw new FreeGateException(FreeGateException.Code.NOTHING_TO_CHOOSE);
        return new Target(b.planCode(), p, b.at().toString(), false);
    }

    // ── read ────────────────────────────────────────────────────────────────────

    public Map<String, Object> view(UUID tenantId) {
        Target t = target(tenantId);
        KeepPieceRules.Plan plan = KeepPieceRules.plan(jdbc, tenantId, t.pieceLimit());
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("planCode", t.planCode());
        target.put("pieceLimit", t.pieceLimit());
        target.put("at", t.at());
        target.put("onFree", t.onFree());
        out.put("target", target);
        Map<String, Object> loc = new LinkedHashMap<>();
        if (plan.locationId() != null) {
            loc.put("id", plan.locationId().toString());
            loc.put("name", jdbc.queryForObject("SELECT name FROM locations WHERE id = ? AND tenant_id = ?",
                String.class, plan.locationId(), tenantId));
        }
        out.put("location", loc);
        out.put("method", jdbc.query("SELECT method FROM billing_keep_piece_choices WHERE tenant_id = ?",
            rs -> rs.next() ? rs.getString(1) : "variants", tenantId));
        out.put("limit", t.pieceLimit());
        out.put("alwaysKept", plan.alwaysKept());
        out.put("alwaysKeptBreakdown", breakdown(tenantId));
        out.put("room", plan.room());
        out.put("sellable", plan.candidates().size());
        out.put("kept", plan.kept().size());
        out.put("aside", plan.aside().size());
        out.put("asideElsewhere", KeepPieceRules.availableElsewhere(jdbc, tenantId, plan.locationId()).size());
        out.put("roomLeft", plan.roomLeft());
        out.put("stillToPutAside", plan.stillToPutAside());
        out.put("fits", plan.fits());
        out.put("keepScans", plan.keepScans().size());
        out.put("asideScans", plan.asideScans().size());
        out.put("variants", variants(tenantId, plan));
        return out;
    }

    private Map<String, Object> breakdown(UUID tenantId) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : List.of("reserved", "packed", "damaged", "lost", "other")) out.put(k, 0L);
        jdbc.query("SELECT CASE WHEN p.status::text IN ('reserved') THEN 'reserved' "
                + "WHEN p.status::text IN ('packed', 'awaiting_pickup') THEN 'packed' "
                + "WHEN p.status::text = 'damaged' THEN 'damaged' WHEN p.status::text = 'lost' THEN 'lost' "
                + "ELSE 'other' END AS k, count(*) FROM pieces p WHERE p.tenant_id = ? AND "
                + KeepPieceRules.ALWAYS_KEPT_SQL + " GROUP BY 1",
            rs -> { out.put(rs.getString(1), rs.getLong(2)); }, tenantId);
        return out;
    }

    private List<Map<String, Object>> variants(UUID tenantId, KeepPieceRules.Plan plan) {
        Map<UUID, int[]> per = new LinkedHashMap<>();   // inStock, kept, keepScanned, asideScanned, growIfTicked
        for (KeepPieceRules.Candidate c : plan.candidates()) {
            int[] a = per.computeIfAbsent(c.variantId(), k -> new int[5]);
            a[0]++;
            if (plan.kept().contains(c.id())) a[1]++;
            if (plan.keepScans().contains(c.id())) a[2]++;
            if (plan.asideScans().contains(c.id())) a[3]++;
            boolean explicitKeep = !plan.asideScans().contains(c.id())
                && (plan.tickedVariants().contains(c.variantId()) || plan.keepScans().contains(c.id()));
            if (!explicitKeep && !plan.asideScans().contains(c.id())) a[4]++;
        }
        if (per.isEmpty()) return List.of();
        Map<UUID, Map<String, Object>> names = new HashMap<>();
        jdbc.query("SELECT v.id, pr.title AS product_title, v.title AS variant_title, v.sku FROM variants v "
                + "JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = v.tenant_id "
                + "WHERE v.tenant_id = ? AND v.id = ANY(?)", rs -> {
                Map<String, Object> m = new HashMap<>();
                m.put("productTitle", rs.getString("product_title"));
                m.put("variantTitle", rs.getString("variant_title"));
                m.put("sku", rs.getString("sku"));
                names.put(rs.getObject("id", UUID.class), m);
            }, tenantId, per.keySet().toArray(new UUID[0]));
        boolean keepMode = plan.tickedVariants().stream().anyMatch(per::containsKey) || !plan.keepScans().isEmpty();
        long roomLeft = plan.roomLeft();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<UUID, int[]> e : per.entrySet()) {
            int[] a = e.getValue();
            Map<String, Object> n = names.getOrDefault(e.getKey(), Map.of());
            Map<String, Object> m = new LinkedHashMap<>();
            boolean ticked = plan.tickedVariants().contains(e.getKey());
            m.put("variantId", e.getKey().toString());
            m.put("productTitle", n.get("productTitle"));
            m.put("variantTitle", n.get("variantTitle"));
            m.put("sku", n.get("sku"));
            m.put("inStock", a[0]);
            m.put("kept", a[1]);
            m.put("aside", a[0] - a[1]);
            m.put("keepScanned", a[2]);
            m.put("asideScanned", a[3]);
            m.put("ticked", ticked);
            // Ticking it adds its not-yet-kept pieces (all of the variant's when nothing is picked to keep yet).
            long grow = keepMode ? a[4] : a[0] - a[3];
            m.put("tooBig", !ticked && grow > (keepMode ? roomLeft : plan.room()));
            out.add(m);
        }
        out.sort((x, y) -> {
            int c = String.valueOf(x.get("productTitle")).compareToIgnoreCase(String.valueOf(y.get("productTitle")));
            return c != 0 ? c : String.valueOf(x.get("variantTitle")).compareToIgnoreCase(String.valueOf(y.get("variantTitle")));
        });
        return out;
    }

    // ── writes (caller's transaction; one lock per tenant) ─────────────────────

    private void lock(UUID tenantId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":keep-picker");
    }

    private void touch(UUID tenantId, UUID userId) {
        jdbc.update("""
                INSERT INTO billing_keep_piece_choices (tenant_id, location_id, updated_by)
                VALUES (?, ?, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET updated_by = EXCLUDED.updated_by, updated_at = now()
                """, tenantId, KeepPieceRules.mainLocation(jdbc, tenantId), userId);
    }

    public Map<String, Object> setMethod(UUID tenantId, UUID userId, String method) {
        if (!Set.of("variants", "keep", "aside").contains(method)) {
            throw new FreeGateException(FreeGateException.Code.INVALID_STEP);
        }
        target(tenantId);
        lock(tenantId);
        touch(tenantId, userId);
        jdbc.update("UPDATE billing_keep_piece_choices SET method = ? WHERE tenant_id = ?", method, tenantId);
        return view(tenantId);
    }

    /** Only the main warehouse can be the kept location (Shopify stock lives there). */
    public Map<String, Object> setLocation(UUID tenantId, UUID userId, UUID locationId) {
        target(tenantId);
        UUID main = KeepPieceRules.mainLocation(jdbc, tenantId);
        if (main == null || !main.equals(locationId)) {
            throw new FreeGateException(FreeGateException.Code.LOCATION_NOT_KEEPABLE);
        }
        lock(tenantId);
        touch(tenantId, userId);
        jdbc.update("UPDATE billing_keep_piece_choices SET location_id = ? WHERE tenant_id = ?", locationId, tenantId);
        return view(tenantId);
    }

    /** Tick (keep all its pieces) or untick a whole variant. A tick that doesn't fit is refused. */
    public Map<String, Object> tick(UUID tenantId, UUID userId, UUID variantId, boolean on) {
        Target t = target(tenantId);
        lock(tenantId);
        touch(tenantId, userId);
        if (!on) {
            jdbc.update("DELETE FROM billing_keep_choice_variants WHERE tenant_id = ? AND variant_id = ?", tenantId,
                variantId);
            return view(tenantId);
        }
        Integer known = jdbc.queryForObject("SELECT count(*) FROM variants WHERE id = ? AND tenant_id = ?",
            Integer.class, variantId, tenantId);
        if (known == null || known == 0) throw new FreeGateException(FreeGateException.Code.NOTHING_TO_CHOOSE);
        jdbc.update("INSERT INTO billing_keep_choice_variants (tenant_id, variant_id) VALUES (?, ?) "
            + "ON CONFLICT DO NOTHING", tenantId, variantId);
        if (!KeepPieceRules.plan(jdbc, tenantId, t.pieceLimit()).fits()) {
            jdbc.update("DELETE FROM billing_keep_choice_variants WHERE tenant_id = ? AND variant_id = ?", tenantId,
                variantId);
            throw new FreeGateException(FreeGateException.Code.VARIANT_TOO_BIG);
        }
        return view(tenantId);
    }

    /**
     * A scan: {@code mode} keep | aside. Refusals are answered as a 200 body {result: rejected, code, …} (the scan
     * screens' shape): UNKNOWN_PIECE (also another store's piece), ALWAYS_KEPT / CANT_PUT_ASIDE (reserved, packed,
     * damaged, lost …), NOT_IN_STOCK, NOT_IN_KEPT_LOCATION, ALREADY_SCANNED, NO_ROOM.
     */
    public Map<String, Object> scan(UUID tenantId, UUID userId, String code, String mode) {
        if (!"keep".equals(mode) && !"aside".equals(mode)) {
            throw new FreeGateException(FreeGateException.Code.INVALID_STEP);
        }
        Target t = target(tenantId);
        lock(tenantId);
        String lookup = ScanInputNormalizer.normalizePiece(code == null ? "" : code.trim());
        Map<String, Object> out = new LinkedHashMap<>();
        if (lookup == null || lookup.isBlank()) return rejected(out, "UNKNOWN_PIECE");
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT p.id, p.status::text AS status, p.variant_id, p.current_location_id, p.short_code, "
            + "       (SELECT o.number FROM allocations a JOIN order_items oi ON oi.id = a.order_item_id "
            + "          AND oi.tenant_id = a.tenant_id JOIN merchant_orders o ON o.id = oi.order_id "
            + "          AND o.tenant_id = oi.tenant_id WHERE a.piece_id = p.id AND a.tenant_id = p.tenant_id "
            + "          AND a.status IN ('active', 'packed') ORDER BY a.allocated_at DESC LIMIT 1) AS order_number "
            + "FROM pieces p WHERE p.tenant_id = ? AND (p.barcode = ? OR p.id = ? OR p.short_code = ?)",
            tenantId, lookup, lookup, lookup);
        if (rows.isEmpty()) return rejected(out, "UNKNOWN_PIECE");
        Map<String, Object> p = rows.get(0);
        String pieceId = (String) p.get("id");
        String status = (String) p.get("status");
        out.put("pieceId", pieceId);
        out.put("pieceCode", p.get("short_code") != null ? p.get("short_code") : pieceId);
        putVariant(out, tenantId, (UUID) p.get("variant_id"));
        Boolean alwaysKept = jdbc.queryForObject("SELECT " + KeepPieceRules.ALWAYS_KEPT_SQL
            + " FROM pieces p WHERE p.id = ? AND p.tenant_id = ?", Boolean.class, pieceId, tenantId);
        if (Boolean.TRUE.equals(alwaysKept)) {
            out.put("status", "awaiting_pickup".equals(status) ? "packed" : status);
            if (p.get("order_number") != null) out.put("orderNumber", p.get("order_number"));
            return rejected(out, "keep".equals(mode) ? "ALWAYS_KEPT" : "CANT_PUT_ASIDE");
        }
        if (!"available".equals(status) && !"plan_held".equals(status)) return rejected(out, "NOT_IN_STOCK");
        KeepPieceRules.Plan before = KeepPieceRules.plan(jdbc, tenantId, t.pieceLimit());
        if (before.locationId() == null || !before.locationId().equals(p.get("current_location_id"))) {
            return rejected(out, "NOT_IN_KEPT_LOCATION");
        }
        String existing = jdbc.query("SELECT choice FROM billing_keep_choice_scans WHERE tenant_id = ? AND piece_id = ?",
            rs -> rs.next() ? rs.getString(1) : null, tenantId, pieceId);
        if (mode.equals(existing)) return rejected(out, "ALREADY_SCANNED");
        touch(tenantId, userId);
        jdbc.update("""
                INSERT INTO billing_keep_choice_scans (tenant_id, piece_id, choice, variant_id, scanned_by)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, piece_id) DO UPDATE SET choice = EXCLUDED.choice, scanned_by = EXCLUDED.scanned_by,
                       scanned_at = now()
                """, tenantId, pieceId, mode, p.get("variant_id"), userId);
        if ("keep".equals(mode) && !KeepPieceRules.plan(jdbc, tenantId, t.pieceLimit()).fits()) {
            if (existing == null) {
                jdbc.update("DELETE FROM billing_keep_choice_scans WHERE tenant_id = ? AND piece_id = ?", tenantId, pieceId);
            } else {
                jdbc.update("UPDATE billing_keep_choice_scans SET choice = ? WHERE tenant_id = ? AND piece_id = ?",
                    existing, tenantId, pieceId);
            }
            return rejected(out, "NO_ROOM");
        }
        out.put("result", "ok");
        out.put("mode", mode);
        out.put("summary", summary(tenantId, t));
        return out;
    }

    /** Undo one scan. */
    public Map<String, Object> unscan(UUID tenantId, String pieceId) {
        Target t = target(tenantId);
        lock(tenantId);
        jdbc.update("DELETE FROM billing_keep_choice_scans WHERE tenant_id = ? AND piece_id = ?", tenantId, pieceId);
        return summary(tenantId, t);
    }

    /** "Clear scans" of one mode (null = every scan and every ticked variant). */
    public Map<String, Object> clear(UUID tenantId, String mode) {
        target(tenantId);
        lock(tenantId);
        if (mode == null) {
            jdbc.update("DELETE FROM billing_keep_choice_scans WHERE tenant_id = ?", tenantId);
            jdbc.update("DELETE FROM billing_keep_choice_variants WHERE tenant_id = ?", tenantId);
        } else {
            jdbc.update("DELETE FROM billing_keep_choice_scans WHERE tenant_id = ? AND choice = ?", tenantId, mode);
        }
        return view(tenantId);
    }

    private Map<String, Object> summary(UUID tenantId, Target t) {
        KeepPieceRules.Plan plan = KeepPieceRules.plan(jdbc, tenantId, t.pieceLimit());
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("room", plan.room());
        s.put("kept", plan.kept().size());
        s.put("aside", plan.aside().size());
        s.put("keepScans", plan.keepScans().size());
        s.put("asideScans", plan.asideScans().size());
        s.put("stillToPutAside", plan.stillToPutAside());
        s.put("roomLeft", plan.roomLeft());
        s.put("fits", plan.fits());
        return s;
    }

    private void putVariant(Map<String, Object> out, UUID tenantId, UUID variantId) {
        jdbc.query("SELECT pr.title, v.title FROM variants v JOIN products pr ON pr.id = v.product_id "
            + "AND pr.tenant_id = v.tenant_id WHERE v.id = ? AND v.tenant_id = ?", rs -> {
                out.put("variantId", variantId.toString());
                out.put("productTitle", rs.getString(1));
                out.put("variantTitle", rs.getString(2));
            }, variantId, tenantId);
    }

    private static Map<String, Object> rejected(Map<String, Object> out, String code) {
        out.put("result", "rejected");
        out.put("code", code);
        return out;
    }
}
