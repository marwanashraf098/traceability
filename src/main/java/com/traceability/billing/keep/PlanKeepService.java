package com.traceability.billing.keep;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.account.AuditService;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.PlanUsage;
import com.traceability.billing.recovery.BillingDowngrade;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.inventory.VariantStockService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Kashier S7b — the "choose what to keep" picker (owner, Settings › Billing). {@link #upcoming} names the next boundary
 * at which the keep step will run (a scheduled change / cancel at the period end; a past-due store's move to Free + 7
 * days), {@link #view} what the owner can keep there (with the default rule pre-selected, or their saved choice), and
 * {@link #save} records the choice for THAT boundary (billing_keep_selections, one row per tenant). Nothing here moves
 * anything — {@link PlanKeep} applies the choice at the boundary, re-validated then.
 */
@Service
public class PlanKeepService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final PlanKeep keep;
    private final BillingRecoverySettings recovery;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public PlanKeepService(JdbcTemplate jdbc, PlanKeep keep, BillingRecoverySettings recovery, AuditService audit,
                           PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.keep = keep;
        this.recovery = recovery;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    /** The next keep boundary of this tenant, or null. */
    public record Boundary(String trigger, String key, Instant at, String planCode, String interval, Integer version) {}

    public Boundary upcoming(UUID tenantId) {
        List<Map<String, Object>> subs = jdbc.queryForList("""
                SELECT state, current_period_end, cancel_at_period_end, scheduled_plan_code, scheduled_interval,
                       scheduled_plan_version, past_due_since, trial_ends_at
                  FROM billing_subscriptions WHERE tenant_id = ?
                """, tenantId);
        if (!subs.isEmpty()) {
            Map<String, Object> s = subs.get(0);
            String state = (String) s.get("state");
            Instant endAt = PlanKeep.instant(s.get("current_period_end"));
            if ("active".equals(state) && endAt != null && Boolean.TRUE.equals(s.get("cancel_at_period_end"))) {
                return new Boundary(PlanKeep.TRIGGER_CANCEL, PlanKeep.periodEndKey(PlanKeep.TRIGGER_CANCEL, endAt),
                    endAt, "free", "month", null);
            }
            if ("active".equals(state) && endAt != null && s.get("scheduled_plan_code") != null) {
                return new Boundary(PlanKeep.TRIGGER_SCHEDULED_CHANGE,
                    PlanKeep.periodEndKey(PlanKeep.TRIGGER_SCHEDULED_CHANGE, endAt), endAt,
                    (String) s.get("scheduled_plan_code"), (String) s.get("scheduled_interval"),
                    (Integer) s.get("scheduled_plan_version"));
            }
            if ("past_due".equals(state) && s.get("past_due_since") != null) {
                Instant since = PlanKeep.instant(s.get("past_due_since"));
                Instant at = BillingDowngrade.downgradeAt(since, recovery.downgradeMinGrace()).plus(PlanKeep.PAST_DUE_KEEP_DELAY);
                return new Boundary(PlanKeep.TRIGGER_PAST_DUE_FREE, PlanKeep.pastDueKey(since), at, "free", "month", null);
            }
        }
        if (!subs.isEmpty() && "trialing".equals(subs.get(0).get("state")) && subs.get(0).get("trial_ends_at") != null) {
            // Kashier S8: a trial ends on Free; the keep step is due 7 days after the trial end.
            Instant end = PlanKeep.instant(subs.get(0).get("trial_ends_at"));
            return new Boundary(PlanKeep.TRIGGER_TRIAL_END, PlanKeep.trialEndKey(end),
                end.plus(PlanKeep.TRIAL_END_KEEP_DELAY), "free", "month", null);
        }
        List<Map<String, Object>> pending = jdbc.queryForList(
            "SELECT trigger, boundary_key, due_at FROM billing_keep_runs WHERE tenant_id = ? AND status = 'pending' "
            + "AND trigger IN ('past_due_free', 'trial_end') ORDER BY due_at LIMIT 1", tenantId);
        if (!pending.isEmpty()) {
            return new Boundary((String) pending.get(0).get("trigger"), (String) pending.get(0).get("boundary_key"),
                PlanKeep.instant(pending.get(0).get("due_at")), "free", "month", null);
        }
        return null;
    }

    /** GET /billing/keep — inside the caller's transaction (tenant context set). */
    public Map<String, Object> view(UUID tenantId) {
        Map<String, Object> out = new LinkedHashMap<>();
        Boundary b = upcoming(tenantId);
        if (b == null) {
            out.put("boundary", null);
            return out;
        }
        Entitlements.Effective target = keep.entitlements().forPlan(tenantId, b.planCode(), b.interval(), b.version());
        Entitlements.Limits limits = target.limits();
        PlanKeep.Selection sel = keep.selection(tenantId, b.key());
        PlanKeep.Decision d = keep.decide(tenantId, limits, sel, null);

        Map<String, Object> boundary = new LinkedHashMap<>();
        boundary.put("trigger", b.trigger());
        boundary.put("key", b.key());
        boundary.put("at", b.at().toString());
        boundary.put("planCode", b.planCode());
        out.put("boundary", boundary);
        out.put("applies", keep.applyEnabled() && !keep.dryRun());
        Map<String, Object> lim = new LinkedHashMap<>();
        lim.put("pieces", limits.pieces());
        lim.put("users", limits.users());
        lim.put("locations", limits.locations());
        out.put("limits", lim);
        out.put("chosen", sel != null);
        if (sel != null) out.put("chosenAt", sel.chosenAt().toString());

        // Users: index 0 (the protected owner) is locked.
        Set<UUID> deactivate = new HashSet<>(d.deactivate());
        List<Map<String, Object>> ranked = keep.rankedUsers(tenantId, sel, null);
        List<Map<String, Object>> users = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            Map<String, Object> r = ranked.get(i);
            Map<String, Object> u = new LinkedHashMap<>();
            u.put("id", r.get("id").toString());
            u.put("name", r.get("name"));
            u.put("role", r.get("role"));
            u.put("keep", !deactivate.contains((UUID) r.get("id")));
            if (i == 0 && "owner".equals(r.get("role"))) u.put("locked", true);
            users.add(u);
        }
        out.put("users", users);

        Set<UUID> archive = new HashSet<>(d.archive());
        List<Map<String, Object>> locations = new ArrayList<>();
        for (Map<String, Object> r : keep.rankedLocations(tenantId, sel)) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("id", r.get("id").toString());
            l.put("name", r.get("name"));
            l.put("pieces", ((Number) r.get("pieces")).longValue());
            l.put("keep", !archive.contains((UUID) r.get("id")));
            if (Boolean.TRUE.equals(r.get("is_fulfillment"))) l.put("main", true);
            if (Boolean.TRUE.equals(r.get("must_keep"))) {
                l.put("locked", true);
            } else {
                // 2026-12-10: a busy location can be left out — on the switch date Traced archives it and resolves
                // these blockers itself (LocationBlockers), exactly as the Free gate's confirm.
                List<Map<String, Object>> bl = new ArrayList<>();
                for (LocationBlockers.Blocker blk : LocationBlockers.find(jdbc, tenantId, (UUID) r.get("id"))) {
                    bl.add(LocationBlockers.json(blk));
                }
                if (!bl.isEmpty()) l.put("blockers", bl);
                long here = LocationBlockers.piecesHere(jdbc, tenantId, (UUID) r.get("id"));
                if (here > 0) l.put("piecesHere", here);   // LocationOccupancy — present only when > 0
            }
            locations.add(l);
        }
        out.put("locations", locations);

        // Pieces, per variant: in stock (available), the part that can't be held (committed to orders), what is kept.
        Map<UUID, Integer> holdByVariant = new HashMap<>();
        for (PlanKeep.PieceRef p : d.holdAtArchived()) holdByVariant.merge(p.variantId(), 1, Integer::sum);
        for (PlanKeep.PieceRef p : d.hold()) holdByVariant.merge(p.variantId(), 1, Integer::sum);
        Map<UUID, Long> holdable = new HashMap<>();
        for (PlanKeep.PieceRef p : keep.candidates(tenantId, List.of(), null)) holdable.merge(p.variantId(), 1L, Long::sum);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.variant_id, pr.title AS product_title, v.title AS variant_title, v.sku, count(*) AS in_stock
                  FROM pieces p JOIN variants v ON v.id = p.variant_id JOIN products pr ON pr.id = v.product_id
                  JOIN locations l ON l.id = p.current_location_id AND l.archived_at IS NULL
                 WHERE p.tenant_id = ? AND p.status = 'available'
                 GROUP BY p.variant_id, pr.title, v.title, v.sku
                 ORDER BY pr.title, v.title
                """, tenantId);
        List<Map<String, Object>> variants = new ArrayList<>();
        long inStockTotal = 0;
        for (Map<String, Object> r : rows) {
            UUID v = (UUID) r.get("variant_id");
            long inStock = ((Number) r.get("in_stock")).longValue();
            inStockTotal += inStock;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("variantId", v.toString());
            m.put("productTitle", r.get("product_title"));
            m.put("variantTitle", r.get("variant_title"));
            m.put("sku", r.get("sku"));
            m.put("inStock", inStock);
            m.put("minKeep", Math.max(0, inStock - holdable.getOrDefault(v, 0L)));
            m.put("keep", inStock - holdByVariant.getOrDefault(v, 0));
            variants.add(m);
        }
        long counted = PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES);
        Map<String, Object> pieces = new LinkedHashMap<>();
        pieces.put("counted", counted);
        // Counted pieces that aren't sellable stock (reserved, packed, damaged, on hold, lost, destroyed, …): they stay.
        pieces.put("notHoldable", counted - inStockTotal);
        pieces.put("lostDestroyed", d.lostDestroyed());
        pieces.put("variants", variants);
        out.put("pieces", pieces);
        return out;
    }

    public record Choice(String boundaryKey, List<UUID> userIds, List<UUID> locationIds, Map<UUID, Integer> pieces) {}

    /** PUT /billing/keep — the owner's choice for the upcoming boundary. Caller's tx. */
    public Map<String, Object> save(UUID tenantId, UUID ownerId, Choice c) {
        Boundary b = upcoming(tenantId);
        if (b == null) throw new PlanKeepException(PlanKeepException.Code.NO_KEEP_BOUNDARY);
        if (c == null || !b.key().equals(c.boundaryKey())) {
            throw new PlanKeepException(PlanKeepException.Code.KEEP_BOUNDARY_CHANGED);
        }
        List<UUID> userIds = c.userIds() == null ? List.of() : c.userIds().stream().distinct().toList();
        List<UUID> locationIds = c.locationIds() == null ? List.of() : c.locationIds().stream().distinct().toList();
        Map<UUID, Integer> pieces = c.pieces() == null ? Map.of() : c.pieces();
        if (userIds.size() > 500 || locationIds.size() > 500 || pieces.size() > 20_000) {
            throw new PlanKeepException(PlanKeepException.Code.KEEP_INVALID_CHOICE);
        }
        if (!userIds.isEmpty() && count("SELECT count(*) FROM users WHERE tenant_id = ? AND active AND id = ANY(?)",
                tenantId, userIds.toArray(new UUID[0])) != userIds.size()) {
            throw new PlanKeepException(PlanKeepException.Code.KEEP_INVALID_CHOICE);
        }
        if (!locationIds.isEmpty() && count("SELECT count(*) FROM locations WHERE tenant_id = ? AND archived_at IS NULL "
                + "AND id = ANY(?)", tenantId, locationIds.toArray(new UUID[0])) != locationIds.size()) {
            throw new PlanKeepException(PlanKeepException.Code.KEEP_INVALID_CHOICE);
        }
        Map<String, Integer> pj = new LinkedHashMap<>();
        for (Map.Entry<UUID, Integer> e : pieces.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue() < 0) {
                throw new PlanKeepException(PlanKeepException.Code.KEEP_INVALID_CHOICE);
            }
            pj.put(e.getKey().toString(), e.getValue());
        }
        if (!pj.isEmpty() && count("SELECT count(*) FROM variants WHERE tenant_id = ? AND id = ANY(?)", tenantId,
                pieces.keySet().toArray(new UUID[0])) != pj.size()) {
            throw new PlanKeepException(PlanKeepException.Code.KEEP_INVALID_CHOICE);
        }
        String piecesJson;
        try { piecesJson = JSON.writeValueAsString(pj); } catch (Exception e) { throw new IllegalStateException(e); }
        jdbc.update("""
                INSERT INTO billing_keep_selections (tenant_id, boundary_key, user_ids, location_ids, pieces, chosen_by,
                                                     chosen_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, now())
                ON CONFLICT (tenant_id) DO UPDATE SET boundary_key = EXCLUDED.boundary_key, user_ids = EXCLUDED.user_ids,
                       location_ids = EXCLUDED.location_ids, pieces = EXCLUDED.pieces, chosen_by = EXCLUDED.chosen_by,
                       chosen_at = now()
                """, ps -> {
            ps.setObject(1, tenantId);
            ps.setString(2, b.key());
            ps.setArray(3, ps.getConnection().createArrayOf("uuid", userIds.toArray()));
            ps.setArray(4, ps.getConnection().createArrayOf("uuid", locationIds.toArray()));
            ps.setString(5, piecesJson);
            ps.setObject(6, ownerId);
        });
        audit.record(ownerId, "billing_keep_choice", "tenant", tenantId.toString(),
            Map.of("boundary", b.trigger(), "users", userIds.size(), "locations", locationIds.size(),
                "variants", pj.size()));
        return view(tenantId);
    }

    public TransactionTemplate tx() {
        return tx;
    }

    private long count(String sql, UUID tenantId, UUID[] ids) {
        Long n = jdbc.query(con -> {
            var ps = con.prepareStatement(sql);
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", ids));
            return ps;
        }, rs -> rs.next() ? rs.getLong(1) : 0L);
        return n == null ? 0 : n;
    }
}
