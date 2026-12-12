package com.traceability.billing.freegate;

import com.traceability.billing.keep.LocationBlockers;

import com.traceability.billing.entitlements.Entitlements;
import com.traceability.identity.CustomUserDetails;
import com.traceability.tenancy.TenantContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Free plan gate endpoints (allowed while gated — FreeGateFilter). The owner's steps, confirm and re-apply are
 * owner-only; "Remind the owner" is for managers and workers; "See which" for owners and managers.
 */
@RestController
@RequestMapping("/api/v1/free-gate")
public class FreeGateController {

    private final FreeGates gates;
    private final KeepPiecesService pieces;
    private final JdbcTemplate jdbc;

    public FreeGateController(FreeGates gates, KeepPiecesService pieces, JdbcTemplate jdbc) {
        this.gates = gates;
        this.pieces = pieces;
        this.jdbc = jdbc;
    }

    @GetMapping
    public Map<String, Object> get(@AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return gates.tx().execute(s -> {
            Map<String, Object> me = gates.forMe(tenantId, principal.userId(), principal.role());
            if (me == null) return Map.of("state", "none");
            if (!"owner".equals(principal.role()) || !"setup".equals(me.get("state"))) return me;
            return ownerView(tenantId, principal.userId(), me);
        });
    }

    private Map<String, Object> ownerView(UUID tenantId, UUID ownerId, Map<String, Object> me) {
        Map<String, Object> out = new LinkedHashMap<>(me);
        FreeGates.Gate g = gates.current(tenantId);
        // Paid plan gate (2026-12-10): the limits of the plan the gate keeps the store within (Free, or the paid plan
        // it activated). `freeLimits` stays the same object for older screens.
        Entitlements.Limits free = gates.gateLimits(tenantId, g);
        Map<String, Object> lim = new LinkedHashMap<>();
        lim.put("users", free.users());
        lim.put("locations", free.locations());
        lim.put("pieces", free.pieces());
        out.put("freeLimits", lim);
        out.put("limits", lim);
        out.put("planCode", g == null ? "free" : g.planCode());
        if (g != null && g.paid()) out.put("planInterval", g.planInterval());
        FreeGates.Counts c = gates.counts(tenantId);
        List<Map<String, Object>> plans = gates.plansFor(g, c);
        out.put("plans", plans);
        Map<String, Object> rec = gates.recommended(plans);
        out.put("recommendedPlan", rec == null ? null : rec.get("code"));
        if (g != null && g.paid()) out.put("upgradesAvailable", gates.upgradesAvailable(tenantId));
        java.util.Set<UUID> keptUsers = gates.keptUsers(tenantId, g, ownerId);
        java.util.Set<UUID> keptLocations = KeepPieceRules.keptLocations(jdbc, tenantId);
        out.put("canPickUsers", gates.canPickUsers(tenantId, g));
        out.put("canPickLocations", gates.canPickLocations(tenantId, g));

        List<Map<String, Object>> users = new ArrayList<>();
        for (Map<String, Object> u : jdbc.queryForList("SELECT id, name, role FROM users WHERE tenant_id = ? AND active "
                + "ORDER BY (id = ?) DESC, created_at", tenantId, ownerId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.get("id").toString());
            m.put("name", u.get("name"));
            m.put("role", u.get("role"));
            m.put("keeps", keptUsers.contains((UUID) u.get("id")));
            m.put("you", ownerId.equals(u.get("id")));
            users.add(m);
        }
        out.put("users", users);

        UUID kept = KeepPieceRules.keptLocation(jdbc, tenantId);
        List<Map<String, Object>> locations = new ArrayList<>();
        List<UUID> others = new ArrayList<>();
        for (Map<String, Object> l : jdbc.queryForList("SELECT l.id, l.name, l.is_fulfillment, "
                + "(SELECT count(*) FROM pieces p WHERE p.tenant_id = l.tenant_id AND p.current_location_id = l.id "
                + " AND p.status IN ('available', 'reserved', 'packed', 'awaiting_pickup', 'damaged', 'on_hold', "
                + " 'return_pending_inspection')) AS pieces "
                + "FROM locations l WHERE l.tenant_id = ? AND l.archived_at IS NULL "
                + "ORDER BY l.is_fulfillment DESC, l.created_at", tenantId)) {
            UUID id = (UUID) l.get("id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id.toString());
            m.put("name", l.get("name"));
            m.put("pieces", ((Number) l.get("pieces")).longValue());
            m.put("main", Boolean.TRUE.equals(l.get("is_fulfillment")));
            m.put("kept", keptLocations.contains(id));
            // 2026-12-10: never blocks — a busy location is archived at confirm; its blockers say what Traced does.
            if (!keptLocations.contains(id)) {
                List<Map<String, Object>> bl = new ArrayList<>();
                for (LocationBlockers.Blocker b : LocationBlockers.find(jdbc, tenantId, id)) bl.add(LocationBlockers.json(b));
                if (!bl.isEmpty()) m.put("blockers", bl);
                long here = LocationBlockers.piecesHere(jdbc, tenantId, id);
                if (here > 0) m.put("piecesHere", here);   // LocationOccupancy — present only when > 0
                others.add(id);
            }
            locations.add(m);
        }
        out.put("locations", locations);

        long pieceLimit = free.pieces() == null ? Long.MAX_VALUE : free.pieces();
        KeepPieceRules.Plan plan = KeepPieceRules.plan(jdbc, tenantId, pieceLimit);
        long elsewhere = KeepPieceRules.availableElsewhere(jdbc, tenantId, keptLocations).size();
        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("keptLocation", locations.stream().filter(m -> Boolean.TRUE.equals(m.get("kept")))
            .map(m -> m.get("name")).findFirst().orElse(null));
        confirm.put("keptLocations", locations.stream().filter(m -> Boolean.TRUE.equals(m.get("kept")))
            .map(m -> m.get("name")).toList());
        confirm.put("keptUsers", users.stream().filter(m -> Boolean.TRUE.equals(m.get("keeps")))
            .map(m -> m.get("name")).toList());
        confirm.put("sellableKept", plan.kept().size());
        confirm.put("alwaysKept", plan.alwaysKept());
        confirm.put("total", plan.kept().size() + plan.alwaysKept());
        confirm.put("limit", free.pieces());
        confirm.put("signedOut", Math.max(0, users.size() - keptUsers.size()));
        confirm.put("archived", others.size());
        confirm.put("held", plan.aside().size() + elsewhere);
        confirm.put("fits", plan.fits());
        confirm.put("actions", LocationBlockers.actions(jdbc, tenantId, others));
        out.put("confirm", confirm);
        out.put("now", Instant.now().toString());
        return out;
    }

    public record StepBody(Integer step) {}

    @PutMapping("/step")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> step(@RequestBody StepBody body) {
        UUID tenantId = TenantContext.require();
        gates.tx().executeWithoutResult(s -> gates.saveStep(tenantId, body == null || body.step() == null ? 0 : body.step()));
        return Map.of("step", body.step());
    }

    public record UsersBody(List<UUID> userIds) {}

    /** Paid plan gate step 1 (plans with more than one user): which users stay; the owner always does. */
    @PutMapping("/users")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> users(@RequestBody UsersBody body, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        List<UUID> kept = gates.tx().execute(s -> gates.saveUsers(tenantId, principal.userId(),
            body == null ? null : body.userIds()));
        return Map.of("userIds", kept.stream().map(UUID::toString).toList());
    }

    public record LocationsBody(List<UUID> locationIds) {}

    /** Paid plan gate step 2 (plans with more than one location): which locations stay; the main warehouse always. */
    @PutMapping("/locations")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> locations(@RequestBody LocationsBody body) {
        UUID tenantId = TenantContext.require();
        List<UUID> kept = gates.tx().execute(s -> gates.saveLocations(tenantId,
            body == null ? null : body.locationIds()));
        return Map.of("locationIds", kept.stream().map(UUID::toString).toList());
    }

    public record ConfirmBody(Boolean acknowledged) {}

    @PostMapping("/confirm")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> confirm(@RequestBody ConfirmBody body, @AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return gates.tx().execute(s -> gates.confirm(tenantId, principal.userId(),
            body != null && Boolean.TRUE.equals(body.acknowledged())));
    }

    /** Settings › Billing on Free: apply the changed piece choice now. */
    @PostMapping("/reapply")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> reapply(@AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return gates.tx().execute(s -> gates.reapply(tenantId, principal.userId()));
    }

    @PostMapping("/remind")
    @PreAuthorize("hasAnyRole('MANAGER', 'WORKER')")
    public Map<String, Object> remind(@AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = TenantContext.require();
        return gates.tx().execute(s -> gates.remind(tenantId, principal.userId()));
    }

    @GetMapping("/held")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public Map<String, Object> held() {
        UUID tenantId = TenantContext.require();
        return gates.tx().execute(s -> {
            Map<String, Object> out = new LinkedHashMap<>();
            FreeGates.Gate g = gates.current(tenantId);
            out.put("hideAt", g == null ? null : g.hideAt().toString());
            out.put("heldPieces", gates.heldPieces(tenantId));
            out.put("shopifyDown", gates.shopifyReduction(tenantId));
            out.put("variants", gates.heldByVariant(tenantId));
            return out;
        });
    }
}
