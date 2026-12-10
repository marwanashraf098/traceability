package com.traceability.billing.freegate;

import com.traceability.billing.entitlements.PlanUsage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * THE "which pieces stay sellable" rule of the keep picker (Free plan gate step 3 and Settings › Billing), on the
 * caller's JdbcTemplate (its transaction and tenant context). Never re-derive it.
 *
 * <ul>
 *   <li><b>Always kept</b> — every piece that counts toward the plan limit and can't be put aside: counted and not
 *       {@code available} (reserved, packed, awaiting pickup, damaged, lost, …), anywhere in the store. They count
 *       first.</li>
 *   <li><b>Room</b> = the plan's piece limit − always kept (never below 0).</li>
 *   <li><b>Candidates</b> — the pieces the owner chooses between: {@code available} or {@code plan_held} pieces at the
 *       kept locations ({@link #keptLocations}: the kept location, plus a paid plan gate's other kept locations),
 *       oldest first. Available pieces anywhere else are put aside (their location is archived).</li>
 *   <li><b>Choice</b> — whole variants ticked, pieces scanned to keep, pieces scanned to put aside. When anything is
 *       picked to keep (a ticked variant or a keep scan) the kept set is exactly those pieces minus the aside scans
 *       and the rest is put aside; otherwise (only aside scans, or nothing) every candidate not scanned aside is
 *       kept. Fits = kept ≤ room.</li>
 *   <li><b>Default</b> (the owner never confirmed) — the oldest candidates, up to the room.</li>
 * </ul>
 */
public final class KeepPieceRules {

    /** Counted statuses that can't be put aside, named on the picker. */
    public static final String ALWAYS_KEPT_SQL =
        "(" + PlanUsage.countedPieceSql("p") + " AND p.status <> 'available')";

    private KeepPieceRules() {}

    public record Candidate(String id, UUID variantId) {}

    public record Plan(UUID locationId, long limit, long alwaysKept, long room, List<Candidate> candidates,
                       Set<String> kept, Set<String> aside, Set<UUID> tickedVariants, Set<String> keepScans,
                       Set<String> asideScans, boolean anyChoice) {
        public boolean fits() { return kept.size() <= room; }
        public long roomLeft() { return Math.max(0, room - kept.size()); }
        /** Units that still have to go aside for the choice to fit. */
        public long stillToPutAside() { return Math.max(0, kept.size() - room); }
        public Map<UUID, Integer> keptByVariant() {
            Map<UUID, Integer> out = new LinkedHashMap<>();
            for (Candidate c : candidates) {
                out.merge(c.variantId(), kept.contains(c.id()) ? 1 : 0, Integer::sum);
            }
            return out;
        }
    }

    /** The kept location the picker works on: the stored choice, else the main warehouse. */
    public static UUID keptLocation(JdbcTemplate jdbc, UUID tenantId) {
        UUID chosen = jdbc.query("SELECT c.location_id FROM billing_keep_piece_choices c JOIN locations l "
                + "ON l.id = c.location_id AND l.tenant_id = c.tenant_id "
                + "WHERE c.tenant_id = ? AND l.archived_at IS NULL",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
        if (chosen != null) return chosen;
        return mainLocation(jdbc, tenantId);
    }

    /**
     * Every kept location: the kept location ({@link #keptLocation}) first, then — paid plan gate (2026-12-10) — the
     * live locations the open / applied paid gate keeps (the owner's pick, the default until then).
     */
    public static Set<UUID> keptLocations(JdbcTemplate jdbc, UUID tenantId) {
        return keptLocations(jdbc, tenantId, keptLocation(jdbc, tenantId));
    }

    public static Set<UUID> keptLocations(JdbcTemplate jdbc, UUID tenantId, UUID primary) {
        Set<UUID> out = new LinkedHashSet<>();
        if (primary != null) out.add(primary);
        out.addAll(jdbc.queryForList("""
                SELECT l.id FROM billing_free_gates g
                  JOIN LATERAL unnest(g.kept_location_ids) WITH ORDINALITY AS k(id, n) ON true
                  JOIN locations l ON l.id = k.id AND l.tenant_id = g.tenant_id AND l.archived_at IS NULL
                 WHERE g.tenant_id = ? AND g.plan_code <> 'free' AND g.state <> 'cleared'
                 ORDER BY k.n
                """, UUID.class, tenantId));
        return out;
    }

    public static UUID mainLocation(JdbcTemplate jdbc, UUID tenantId) {
        return jdbc.query("SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment AND archived_at IS NULL "
                + "ORDER BY created_at LIMIT 1", rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
    }

    public static long alwaysKept(JdbcTemplate jdbc, UUID tenantId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM pieces p WHERE p.tenant_id = ? AND " + ALWAYS_KEPT_SQL,
            Long.class, tenantId);
        return n == null ? 0 : n;
    }

    public static List<Candidate> candidates(JdbcTemplate jdbc, UUID tenantId, UUID locationId) {
        if (locationId == null) return List.of();
        return candidates(jdbc, tenantId, Set.of(locationId));
    }

    public static List<Candidate> candidates(JdbcTemplate jdbc, UUID tenantId, Set<UUID> locationIds) {
        if (locationIds.isEmpty()) return List.of();
        return jdbc.query("SELECT p.id, p.variant_id FROM pieces p WHERE p.tenant_id = ? "
                + "AND p.current_location_id = ANY(?::uuid[]) AND p.status IN ('available', 'plan_held') "
                + "ORDER BY p.created_at, p.id",
            (rs, i) -> new Candidate(rs.getString(1), rs.getObject(2, UUID.class)), tenantId,
            FreeGates.uuidArray(locationIds));
    }

    /** The owner's choice applied (see the class doc). {@code limit} = the target plan's piece limit. */
    public static Plan plan(JdbcTemplate jdbc, UUID tenantId, long limit) {
        UUID location = keptLocation(jdbc, tenantId);
        long always = alwaysKept(jdbc, tenantId);
        long room = Math.max(0, limit - always);
        List<Candidate> cands = candidates(jdbc, tenantId, keptLocations(jdbc, tenantId, location));
        Set<UUID> ticked = new HashSet<>(jdbc.queryForList(
            "SELECT variant_id FROM billing_keep_choice_variants WHERE tenant_id = ?", UUID.class, tenantId));
        Set<String> keepScans = new HashSet<>();
        Set<String> asideScans = new HashSet<>();
        jdbc.query("SELECT piece_id, choice FROM billing_keep_choice_scans WHERE tenant_id = ?", rs -> {
            if ("keep".equals(rs.getString(2))) keepScans.add(rs.getString(1));
            else asideScans.add(rs.getString(1));
        }, tenantId);
        return compose(location, limit, always, room, cands, ticked, keepScans, asideScans);
    }

    static Plan compose(UUID location, long limit, long always, long room, List<Candidate> cands, Set<UUID> ticked,
                        Set<String> keepScans, Set<String> asideScans) {
        Set<String> explicitKeep = new LinkedHashSet<>();
        Set<String> candIds = new HashSet<>();
        for (Candidate c : cands) {
            candIds.add(c.id());
            if ((ticked.contains(c.variantId()) || keepScans.contains(c.id())) && !asideScans.contains(c.id())) {
                explicitKeep.add(c.id());
            }
        }
        boolean keepMode = !explicitKeep.isEmpty();
        Set<String> kept = new LinkedHashSet<>();
        Set<String> aside = new LinkedHashSet<>();
        for (Candidate c : cands) {
            boolean keep = keepMode ? explicitKeep.contains(c.id()) : !asideScans.contains(c.id());
            (keep ? kept : aside).add(c.id());
        }
        Set<String> ks = new HashSet<>(keepScans);
        ks.retainAll(candIds);
        Set<String> as = new HashSet<>(asideScans);
        as.retainAll(candIds);
        boolean any = !ticked.isEmpty() || !ks.isEmpty() || !as.isEmpty();
        return new Plan(location, limit, always, room, cands, kept, aside, ticked, ks, as, any);
    }

    /** The default when the owner never chose: the oldest candidates up to the room are kept. */
    public static Plan defaultPlan(JdbcTemplate jdbc, UUID tenantId, long limit) {
        UUID location = mainLocation(jdbc, tenantId);
        long always = alwaysKept(jdbc, tenantId);
        long room = Math.max(0, limit - always);
        List<Candidate> cands = candidates(jdbc, tenantId, keptLocations(jdbc, tenantId, location));
        Set<String> kept = new LinkedHashSet<>();
        Set<String> aside = new LinkedHashSet<>();
        for (Candidate c : cands) (kept.size() < room ? kept : aside).add(c.id());
        return new Plan(location, limit, always, room, cands, kept, aside, Set.of(), Set.of(), Set.of(), false);
    }

    /** Available pieces at every live location other than {@code keptLocation} — put aside with their location. */
    public static List<String> availableElsewhere(JdbcTemplate jdbc, UUID tenantId, UUID keptLocation) {
        return availableElsewhere(jdbc, tenantId, keptLocations(jdbc, tenantId, keptLocation));
    }

    /** Available pieces at every location outside {@code keptLocations} (or at none). */
    public static List<String> availableElsewhere(JdbcTemplate jdbc, UUID tenantId, Set<UUID> keptLocations) {
        return new ArrayList<>(jdbc.queryForList("SELECT p.id FROM pieces p WHERE p.tenant_id = ? "
                + "AND p.status = 'available' AND (p.current_location_id IS NULL "
                + "OR NOT (p.current_location_id = ANY(?::uuid[]))) ORDER BY p.created_at, p.id",
            String.class, tenantId, FreeGates.uuidArray(keptLocations)));
    }

    /** True when the tenant has any picker choice at all (scans or ticked variants). */
    public static boolean anyChoice(JdbcTemplate jdbc, UUID tenantId) {
        Boolean b = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM billing_keep_choice_variants WHERE tenant_id = ?) "
            + "OR EXISTS (SELECT 1 FROM billing_keep_choice_scans WHERE tenant_id = ?)", Boolean.class, tenantId, tenantId);
        return Boolean.TRUE.equals(b);
    }
}
