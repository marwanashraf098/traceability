package com.traceability.billing.keep;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.account.UserService;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.PlanUsage;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.inventory.InventoryLedger;
import com.traceability.inventory.PieceNotFoundException;
import com.traceability.inventory.PieceStatus;
import com.traceability.inventory.PlanHoldShopifySync;
import com.traceability.inventory.ShopifyInventoryService;
import com.traceability.inventory.StateConflictException;
import com.traceability.inventory.TransitionContext;
import com.traceability.inventory.VariantStockService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Kashier S7b (approved by Marawan 2026-12-05, S7 Step 0 Q5–Q8) — "choose what to keep". THE engine of the keep step
 * at a plan boundary and of the restore after an upgrade. Everything runs in the CALLER's transaction (tenant context
 * set): a boundary is applied in the same transaction as the plan switch.
 *
 * <p>{@link #settle}: the target is {@link Entitlements#effective} — read after the switch, so it is the new plan.
 * <ul>
 *   <li><b>Users</b> over the limit → deactivated through {@link UserService#deactivateForPlan} (reason 'plan', sessions
 *       revoked). Kept first: the protected owner (who scheduled the change, else the oldest active owner), then the
 *       owner's choice, then — the default rule — owners, most recent sign-in, newest.</li>
 *   <li><b>Locations</b> over the limit → archived (reason 'plan', pieces left in place) and their available pieces
 *       held. Always kept: the main warehouse and the default location. A busy location (an open transfer or a draft /
 *       live bazar) is NOT kept for being busy (2026-12-10): it is archived and {@link LocationBlockers} resolves its
 *       blockers first — preparing transfers cancelled, bazars ended / drafts deleted, in-transit pieces held when
 *       they come back ({@link #arrivedGood}). Then the owner's choice, then most counted pieces, then latest
 *       activity.</li>
 *   <li><b>Pieces</b> over the limit → {@code available → plan_held}. Only available pieces; at the main warehouse at
 *       most {@link VariantStockService}'s available per variant (never committed stock). The owner's "keep N of
 *       variant X" first (the oldest N kept), then the default rule: keep the oldest, hold the newest. A piece another
 *       scan takes first (StateConflict) is skipped and the next candidate is held. Lost / destroyed pieces keep
 *       counting and can't be held — a store can stay over its limit.</li>
 *   <li><b>Releases</b> (always, whatever the switches): under the new limits, plan-deactivated users are reactivated,
 *       plan-archived locations un-archived, plan-held pieces (oldest first, at live locations) released — never a
 *       hand-deactivated user or hand-archived location. A released piece whose hold reached Shopify gets +1
 *       ({@code plan_release}).</li>
 * </ul>
 *
 * <p>Switches: {@code TRACED_BILLING_KEEP_APPLY_ENABLED} (false — no hold / deactivation / archive at all) and
 * {@code TRACED_BILLING_KEEP_DRY_RUN} (true — logs WOULD HOLD / DEACTIVATE / ARCHIVE with counts and records a
 * 'dry_run' run; nothing changes).
 *
 * <p>A failed-payment move to Free is applied 7 days later ({@link #scheduleAfterFree} → 'pending' run →
 * {@link PlanKeepJob}).
 */
@Service
public class PlanKeep implements com.traceability.inventory.TransferArrivalHook {

    private static final Logger log = LoggerFactory.getLogger(PlanKeep.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String TRIGGER_SCHEDULED_CHANGE = "scheduled_change";
    public static final String TRIGGER_CANCEL = "cancel";
    public static final String TRIGGER_PAST_DUE_FREE = "past_due_free";
    public static final String TRIGGER_UPGRADE = "upgrade";
    /** Kashier S8 — a trial ended (or a no-row tenant reached its paid start date): the keep step 7 days later. */
    public static final String TRIGGER_TRIAL_END = "trial_end";
    /** Free plan gate (2026-12-10): holds applied by the gate — confirm, the default at hide time, a re-apply. */
    public static final String TRIGGER_FREE_GATE = "free_gate";
    /** Kashier S8 — the keep step after a trial end is due this long after the trial's end. */
    public static final Duration TRIAL_END_KEEP_DELAY = Duration.ofDays(7);
    public static final Duration PAST_DUE_KEEP_DELAY = Duration.ofDays(7);

    private final JdbcTemplate jdbc;
    private final Entitlements entitlements;
    private final UserService users;
    private final PlanHoldShopifySync holdSync;
    private final ShopifyInventoryService inventory;
    private final BillingNotices notices;
    private final ObjectProvider<KashierProvider> kashier;
    private boolean applyEnabled;
    private boolean dryRun;

    public PlanKeep(JdbcTemplate jdbc, Entitlements entitlements, UserService users, PlanHoldShopifySync holdSync,
                    @Lazy ShopifyInventoryService inventory, BillingNotices notices,
                    ObjectProvider<KashierProvider> kashier,
                    @Value("${traced.billing.keep.apply-enabled:false}") boolean applyEnabled,
                    @Value("${traced.billing.keep.dry-run:true}") boolean dryRun) {
        this.jdbc = jdbc;
        this.entitlements = entitlements;
        this.users = users;
        this.holdSync = holdSync;
        this.inventory = inventory;
        this.notices = notices;
        this.kashier = kashier;
        this.applyEnabled = applyEnabled;
        this.dryRun = dryRun;
    }

    /** Free plan gate — while on, a move to Free is kept by the gate (confirm / default), never by settle. */
    private com.traceability.billing.freegate.FreeGateSettings freeGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFreeGateSettings(com.traceability.billing.freegate.FreeGateSettings freeGate) {
        this.freeGate = freeGate;
    }

    /** Plan keep (2026-12-10): a busy location is archived and its blockers resolved — the shared rule. */
    private LocationBlockers blockers;

    @org.springframework.beans.factory.annotation.Autowired
    void setLocationBlockers(LocationBlockers blockers) {
        this.blockers = blockers;
    }

    /** Tests only. */
    public void setSwitches(boolean applyEnabled, boolean dryRun) {
        this.applyEnabled = applyEnabled;
        this.dryRun = dryRun;
    }

    public boolean applyEnabled() { return applyEnabled; }
    public boolean dryRun() { return dryRun; }

    public Entitlements entitlements() { return entitlements; }

    // ── results ─────────────────────────────────────────────────────────────────

    public record Outcome(UUID runId, String status, int heldPieces, int deactivatedUsers, int archivedLocations,
                          int releasedPieces, int reactivatedUsers, int unarchivedLocations) {
        static final Outcome NOTHING = new Outcome(null, "nothing", 0, 0, 0, 0, 0, 0);
        public boolean anything() {
            return heldPieces + deactivatedUsers + archivedLocations + releasedPieces + reactivatedUsers
                + unarchivedLocations > 0;
        }
    }

    /** The decision for one target, before anything moves (also the picker's preview). */
    public record Decision(List<UUID> deactivate, List<UUID> archive, List<PieceRef> holdAtArchived,
                           List<PieceRef> hold, int piecesShort, long lostDestroyed,
                           List<UUID> reactivate, List<UUID> unarchive, int releaseRoom) {
        public int holdCount() { return holdAtArchived.size() + hold.size(); }
        boolean anyHold() { return !deactivate.isEmpty() || !archive.isEmpty() || holdCount() > 0; }
        boolean anyRelease() { return !reactivate.isEmpty() || !unarchive.isEmpty() || releaseRoom > 0; }
    }

    public record PieceRef(String id, UUID variantId, UUID locationId) {}

    /** The owner's choice for one boundary (null = none / for another boundary). */
    public record Selection(Set<UUID> users, Set<UUID> locations, Map<UUID, Integer> pieces, UUID chosenBy,
                            Instant chosenAt) {}

    // ── entry points ────────────────────────────────────────────────────────────

    /**
     * The keep step (and the restore) after the plan switch, in the caller's transaction. {@code boundaryKey} makes a
     * boundary run once (UNIQUE per tenant); an upgrade passes a fresh key. {@code protectedOwner}: the owner who
     * scheduled the change (null → the oldest active owner). Any OTHER pending run of the tenant is cancelled.
     */
    public Outcome settle(UUID tenantId, String trigger, String boundaryKey, UUID protectedOwner) {
        // Exempt (TRACED_BILLING_EXEMPT_TENANTS): nothing held or released, no Shopify write; a due run is closed.
        if (com.traceability.billing.BillingRollout.exempt(tenantId)) {
            log.info("plan keep skipped (billing exempt) tenant={} trigger={}", tenantId, trigger);
            closePending(tenantId, boundaryKey);
            return Outcome.NOTHING;
        }
        lock(tenantId);
        cancelOtherPending(tenantId, boundaryKey);
        Entitlements.Effective target = entitlements.effective(tenantId);
        // Free plan gate: a move to Free is kept by the gate (the owner's confirm, or its default at hide time) —
        // never by a boundary / pending keep run. Restores (upgrade) still run here.
        if (freeGate != null && freeGate.enabled() && !TRIGGER_UPGRADE.equals(trigger)
                && Entitlements.SOURCE_FREE.equals(target.source())) {
            log.info("plan keep left to the Free plan gate tenant={} trigger={}", tenantId, trigger);
            closePending(tenantId, boundaryKey);
            return Outcome.NOTHING;
        }
        Selection sel = selection(tenantId, boundaryKey);
        Decision d = decide(tenantId, target.limits(), sel, protectedOwner);
        boolean holdsWanted = d.anyHold();
        if (!holdsWanted && !d.anyRelease()) {
            closePending(tenantId, boundaryKey);
            return Outcome.NOTHING;
        }
        if (holdsWanted && !applyEnabled) {
            log.info("plan keep OFF (TRACED_BILLING_KEEP_APPLY_ENABLED=false) tenant={} trigger={} would hold={} "
                + "deactivate={} archive={}", tenantId, trigger, d.holdCount(), d.deactivate().size(), d.archive().size());
            holdsWanted = false;
        }
        if (holdsWanted && dryRun) {
            log.info("plan keep DRY RUN tenant={} trigger={} plan={} WOULD HOLD pieces={} WOULD DEACTIVATE users={} "
                + "WOULD ARCHIVE locations={} lost_destroyed={} short={}", tenantId, trigger, target.planCode(),
                d.holdCount(), d.deactivate().size(), d.archive().size(), d.lostDestroyed(), d.piecesShort());
            if (!d.anyRelease()) {
                UUID run = upsertRun(tenantId, trigger, boundaryKey, target, "dry_run");
                if (run != null) updateCounts(run, tenantId, d.holdCount(), d.deactivate().size(), d.archive().size(),
                    0, 0, 0, Map.of("dry_run", true, "short", d.piecesShort()));
                return new Outcome(run, "dry_run", d.holdCount(), d.deactivate().size(), d.archive().size(), 0, 0, 0);
            }
            holdsWanted = false;
        }
        if (!holdsWanted && !d.anyRelease()) {
            closePending(tenantId, boundaryKey);
            return Outcome.NOTHING;
        }
        UUID runId = upsertRun(tenantId, trigger, boundaryKey, target, "applied");
        if (runId == null) {
            log.info("plan keep already ran tenant={} boundary={}", tenantId, boundaryKey);
            return Outcome.NOTHING;
        }
        int deactivated = 0, archived = 0, held = 0;
        Map<UUID, Integer> heldByVariant = new LinkedHashMap<>();
        Map<String, Object> resolvedDetails = null;
        List<UUID> archivedLocationIds = List.of();
        if (holdsWanted) {
            List<String> heldIds = new ArrayList<>();
            for (UUID u : d.deactivate()) if (users.deactivateForPlan(u, runId)) deactivated++;
            // 2026-12-10: blockers first (preparing transfers cancelled — their pieces back where they left from —,
            // bazars ended, drafts deleted), then archive whatever is busy.
            LocationBlockers.Resolved resolved = blockers.resolve(jdbc, tenantId, d.archive(), runId, "plan",
                protectedOwner);
            resolvedDetails = resolved.details();
            List<UUID> archivedIds = new ArrayList<>();
            for (UUID l : d.archive()) {
                int n = jdbc.update("UPDATE locations SET archived_at = now(), archived_by = NULL, archive_reason = 'plan' "
                    + "WHERE id = ? AND tenant_id = ? AND archived_at IS NULL AND NOT is_fulfillment AND NOT is_default",
                    l, tenantId);
                archived += n;
                if (n > 0) archivedIds.add(l);
            }
            archivedLocationIds = archivedIds;
            InventoryLedger ledger = new InventoryLedger(jdbc);
            // Re-read: a cancelled transfer may have put pieces back at a location being archived — held with it.
            List<PieceRef> atArchived = d.archive().isEmpty() ? List.of() : availableAt(tenantId, d.archive());
            for (PieceRef p : atArchived) {
                if (hold(ledger, p, runId)) { heldIds.add(p.id()); heldByVariant.merge(p.variantId(), 1, Integer::sum); }
            }
            // Those extra pieces were already counted: they lower what still has to be held elsewhere.
            int need = Math.max(0, d.hold().size() - Math.max(0, atArchived.size() - d.holdAtArchived().size()));
            for (PieceRef p : candidatesWithSpares(tenantId, d, target.limits(), sel)) {
                if (need <= 0) break;
                if (hold(ledger, p, runId)) {
                    heldIds.add(p.id());
                    heldByVariant.merge(p.variantId(), 1, Integer::sum);
                    need--;
                }
            }
            held = heldIds.size();
            holdSync.claim(jdbc, tenantId, runId, heldIds);
        }
        Release r = release(tenantId, target.limits(), runId);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("plan_code", target.planCode());
        details.put("lost_destroyed", d.lostDestroyed());
        details.put("short", d.piecesShort());
        if (!archivedLocationIds.isEmpty()) details.put("archived_location_ids", ids(archivedLocationIds));
        if (resolvedDetails != null) details.put("resolved", resolvedDetails);
        updateCounts(runId, tenantId, held, deactivated, archived, r.pieces(), r.users(), r.locations(), details);
        ledgerEvent(tenantId, held + deactivated + archived > 0 ? "plan_keep_applied" : "plan_keep_restored", runId,
            trigger, held, deactivated, archived, r);
        if (held + deactivated + archived > 0) noticeHeld(tenantId, runId, target.planCode(), held, deactivated, archived, heldByVariant);
        if (r.pieces() + r.users() + r.locations() > 0) noticeRestored(tenantId, runId, target.planCode(), r);
        log.info("plan keep tenant={} trigger={} run={} held={} deactivated={} archived={} released={} reactivated={} "
            + "unarchived={}", tenantId, trigger, runId, held, deactivated, archived, r.pieces(), r.users(), r.locations());
        return new Outcome(runId, "applied", held, deactivated, archived, r.pieces(), r.users(), r.locations());
    }

    /** After an upgrade: restore what the new limits allow (and cancel a pending past-due keep). Caller's tx. */
    public Outcome afterUpgrade(UUID tenantId) {
        return settle(tenantId, TRIGGER_UPGRADE, TRIGGER_UPGRADE + ":" + UUID.randomUUID(), null);
    }

    /** S6a moved a past_due subscription to Free: the keep step is due 7 days later (Q6). Caller's tx. */
    public void scheduleAfterFree(UUID tenantId, OffsetDateTime pastDueSince, Instant movedAt) {
        Entitlements.Effective free = entitlements.forPlan(tenantId, "free", "month", null);
        Integer version = jdbc.queryForObject(
            "SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'", Integer.class);
        jdbc.update("""
                INSERT INTO billing_keep_runs (tenant_id, trigger, boundary_key, due_at, plan_code, plan_interval,
                                               plan_version, status)
                VALUES (?, 'past_due_free', ?, ?, 'free', 'month', ?, 'pending')
                ON CONFLICT (tenant_id, boundary_key) DO NOTHING
                """, tenantId, pastDueKey(pastDueSince.toInstant()), Timestamp.from(movedAt.plus(PAST_DUE_KEEP_DELAY)),
            version == null ? 1 : version);
        log.info("plan keep scheduled tenant={} due={} limits={}", tenantId, movedAt.plus(PAST_DUE_KEEP_DELAY),
            free.limits());
    }

    /**
     * Kashier S8 (decision 4) — a trial ended (or a no-row tenant reached its paid start date) and the tenant is on Free:
     * the keep step is due {@link #TRIAL_END_KEEP_DELAY} after {@code trialEnd} (restricted until then). Caller's tx.
     */
    public void scheduleAfterTrialEnd(UUID tenantId, Instant trialEnd) {
        Integer version = jdbc.queryForObject(
            "SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'", Integer.class);
        Instant due = trialEnd.plus(TRIAL_END_KEEP_DELAY);
        jdbc.update("""
                INSERT INTO billing_keep_runs (tenant_id, trigger, boundary_key, due_at, plan_code, plan_interval,
                                               plan_version, status)
                VALUES (?, 'trial_end', ?, ?, 'free', 'month', ?, 'pending')
                ON CONFLICT (tenant_id, boundary_key) DO NOTHING
                """, tenantId, trialEndKey(trialEnd), Timestamp.from(due), version == null ? 1 : version);
        log.info("plan keep scheduled after trial end tenant={} due={}", tenantId, due);
    }

    public static String trialEndKey(Instant trialEnd) {
        return TRIGGER_TRIAL_END + ":" + trialEnd.getEpochSecond();
    }

    /** A timestamptz as read through JDBC (queryForList gives java.sql.Timestamp; a typed read OffsetDateTime). */
    public static Instant instant(Object v) {
        if (v == null) return null;
        if (v instanceof Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        if (v instanceof Instant i) return i;
        throw new IllegalArgumentException("not a timestamp: " + v.getClass().getSimpleName());
    }

    public static String pastDueKey(Instant pastDueSince) {
        return TRIGGER_PAST_DUE_FREE + ":" + pastDueSince.getEpochSecond();
    }

    public static String periodEndKey(String trigger, Instant periodEnd) {
        return trigger + ":" + periodEnd.getEpochSecond();
    }

    // ── the decision ────────────────────────────────────────────────────────────

    /** What {@code limits} would change, with the owner's {@code sel} (may be null). Reads only. */
    public Decision decide(UUID tenantId, Entitlements.Limits limits, Selection sel, UUID protectedOwner) {
        List<UUID> deactivate = new ArrayList<>(), reactivate = new ArrayList<>();
        List<UUID> archive = new ArrayList<>(), unarchive = new ArrayList<>();
        // Users.
        List<Map<String, Object>> active = rankedUsers(tenantId, sel, protectedOwner);
        if (limits.users() != null) {
            int keep = Math.max(1, limits.users());
            for (int i = keep; i < active.size(); i++) deactivate.add((UUID) active.get(i).get("id"));
            if (active.size() < limits.users()) {
                int room = limits.users() - active.size();
                for (UUID u : planDeactivatedRanked(tenantId)) { if (room-- <= 0) break; reactivate.add(u); }
            }
        } else {
            reactivate.addAll(planDeactivatedRanked(tenantId));
        }
        // Locations.
        List<Map<String, Object>> live = rankedLocations(tenantId, sel);
        if (limits.locations() != null) {
            int kept = 0;
            for (Map<String, Object> l : live) {
                boolean must = Boolean.TRUE.equals(l.get("must_keep"));
                if (must || kept < limits.locations()) { kept++; continue; }
                archive.add((UUID) l.get("id"));
            }
            if (live.size() < limits.locations()) {
                int room = limits.locations() - live.size();
                for (UUID l : planArchivedRanked(tenantId)) { if (room-- <= 0) break; unarchive.add(l); }
            }
        } else {
            unarchive.addAll(planArchivedRanked(tenantId));
        }
        // Pieces.
        long lostDestroyed = count("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status IN ('lost', 'destroyed')",
            tenantId);
        List<PieceRef> atArchived = archive.isEmpty() ? List.of() : availableAt(tenantId, archive);
        List<PieceRef> hold = new ArrayList<>();
        int shortBy = 0, releaseRoom = 0;
        long counted = PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES);
        if (limits.pieces() != null) {
            long excess = counted - atArchived.size() - limits.pieces();
            if (excess > 0) {
                List<PieceRef> cands = candidates(tenantId, archive, sel);
                for (PieceRef p : cands) { if (hold.size() >= excess) break; hold.add(p); }
                shortBy = (int) Math.max(0, excess - hold.size());
            } else if (excess < 0) {
                releaseRoom = (int) Math.min(Integer.MAX_VALUE, -excess);
            }
        } else {
            releaseRoom = Integer.MAX_VALUE;
        }
        if (!archive.isEmpty() || !hold.isEmpty()) releaseRoom = 0;
        if (releaseRoom > 0 && count("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'", tenantId) == 0) {
            releaseRoom = 0;
        }
        return new Decision(deactivate, archive, atArchived, hold, shortBy, lostDestroyed, reactivate, unarchive,
            releaseRoom);
    }

    /** Active users in KEEP order (index 0 is kept first). */
    List<Map<String, Object>> rankedUsers(UUID tenantId, Selection sel, UUID protectedOwner) {
        List<Map<String, Object>> rows = new ArrayList<>(jdbc.queryForList("""
                SELECT u.id, u.name, u.role::text AS role, u.created_at,
                       (SELECT max(rt.issued_at) FROM refresh_tokens rt
                         WHERE rt.user_id = u.id AND rt.tenant_id = u.tenant_id) AS last_sign_in
                  FROM users u WHERE u.tenant_id = ? AND u.active
                """, tenantId));
        UUID guard = protectedOwner;
        if (protectedOwner == null
                || rows.stream().noneMatch(r -> protectedOwner.equals(r.get("id")) && "owner".equals(r.get("role")))) {
            guard = rows.stream().filter(r -> "owner".equals(r.get("role")))
                .min(Comparator.comparing((Map<String, Object> r) -> instant(r.get("created_at")))
                    .thenComparing(r -> r.get("id").toString()))
                .map(r -> (UUID) r.get("id")).orElse(null);
        }
        final UUID owner = guard;
        rows.sort(Comparator
            .comparingInt((Map<String, Object> r) -> tier((UUID) r.get("id"), instant(r.get("created_at")), owner,
                sel == null ? null : sel.users(), sel))
            .thenComparing(r -> "owner".equals(r.get("role")) ? 0 : 1)
            .thenComparing((Map<String, Object> r) -> instant(r.get("last_sign_in")),
                Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing((Map<String, Object> r) -> instant(r.get("created_at")), Comparator.reverseOrder())
            .thenComparing(r -> r.get("id").toString()));
        return rows;
    }

    /** 0 protected, 1 chosen, 2 added after the choice (or no choice), 3 left out by the owner. */
    private static int tier(UUID id, Instant createdAt, UUID protectedId, Set<UUID> chosen, Selection sel) {
        if (id.equals(protectedId)) return 0;
        if (sel == null) return 2;
        if (chosen.contains(id)) return 1;
        if (createdAt != null && createdAt.isAfter(sel.chosenAt())) return 2;
        return 3;
    }

    private List<UUID> planDeactivatedRanked(UUID tenantId) {
        return jdbc.queryForList("""
                SELECT u.id FROM users u WHERE u.tenant_id = ? AND NOT u.active AND u.deactivated_reason = 'plan'
                 ORDER BY (u.role::text = 'owner') DESC,
                          (SELECT max(rt.issued_at) FROM refresh_tokens rt
                            WHERE rt.user_id = u.id AND rt.tenant_id = u.tenant_id) DESC NULLS LAST,
                          u.created_at DESC, u.id
                """, UUID.class, tenantId);
    }

    /** Live locations in KEEP order; {@code must_keep} rows first. */
    List<Map<String, Object>> rankedLocations(UUID tenantId, Selection sel) {
        List<Map<String, Object>> rows = new ArrayList<>(jdbc.queryForList(
            "SELECT l.id, l.name, l.is_fulfillment, l.is_default, l.created_at, " +
            "       (SELECT count(*) FROM pieces p WHERE p.tenant_id = l.tenant_id AND p.current_location_id = l.id " +
            "          AND " + PlanUsage.countedPieceSql("p") + ") AS pieces, " +
            "       (SELECT max(pe.occurred_at) FROM piece_events pe " +
            "         WHERE pe.tenant_id = l.tenant_id AND pe.location_id = l.id) AS last_activity, " +
            // 2026-12-10: only the main warehouse and the default are always kept — a busy location is archived
            // with its blockers resolved (LocationBlockers), never kept for being busy.
            "       (l.is_fulfillment OR l.is_default) AS must_keep " +
            "FROM locations l WHERE l.tenant_id = ? AND l.archived_at IS NULL", tenantId));
        rows.sort(Comparator
            .comparing((Map<String, Object> r) -> Boolean.TRUE.equals(r.get("must_keep")) ? 0 : 1)
            .thenComparingInt(r -> sel == null ? 2
                : sel.locations().contains((UUID) r.get("id")) ? 1
                : instant(r.get("created_at")).isAfter(sel.chosenAt()) ? 2 : 3)
            .thenComparing((Map<String, Object> r) -> ((Number) r.get("pieces")).longValue(), Comparator.reverseOrder())
            .thenComparing((Map<String, Object> r) -> instant(r.get("last_activity")),
                Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(r -> r.get("id").toString()));
        return rows;
    }

    private List<UUID> planArchivedRanked(UUID tenantId) {
        return jdbc.queryForList(
            "SELECT l.id FROM locations l WHERE l.tenant_id = ? AND l.archived_at IS NOT NULL AND l.archive_reason = 'plan' " +
            "ORDER BY (SELECT count(*) FROM pieces p WHERE p.tenant_id = l.tenant_id AND p.current_location_id = l.id) DESC, " +
            "         l.archived_at DESC, l.id", UUID.class, tenantId);
    }

    private List<PieceRef> availableAt(UUID tenantId, List<UUID> locations) {
        List<PieceRef> out = new ArrayList<>();
        for (UUID l : locations) {
            out.addAll(jdbc.query(
                "SELECT id, variant_id, current_location_id FROM pieces WHERE tenant_id = ? AND current_location_id = ? " +
                "AND status = 'available' ORDER BY created_at DESC, id",
                (rs, i) -> new PieceRef(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)),
                tenantId, l));
        }
        return out;
    }

    /**
     * Holdable pieces in HOLD order (index 0 is held first): available, at a live location not being archived, at
     * the main warehouse at most the variant's available (never committed) stock. Tier A: a chosen variant's pieces
     * beyond its "keep N" (its oldest N kept); B: everything else by the default rule (newest first); C (last resort):
     * a chosen variant's kept N.
     */
    List<PieceRef> candidates(UUID tenantId, List<UUID> archiving, Selection sel) {
        UUID mainId = jdbc.query("SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
        Map<UUID, VariantStockService.VariantStock> stock = new VariantStockService(jdbc).computeAll();
        List<PieceRef> all = jdbc.query(
            "SELECT p.id, p.variant_id, p.current_location_id FROM pieces p " +
            "JOIN locations l ON l.id = p.current_location_id AND l.tenant_id = p.tenant_id AND l.archived_at IS NULL " +
            "WHERE p.tenant_id = ? AND p.status = 'available' ORDER BY p.created_at DESC, p.id",
            (rs, i) -> new PieceRef(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)),
            tenantId);
        Set<UUID> skipLocations = new HashSet<>(archiving);
        // Per variant: how many may be held at main (available, never committed); how many of a chosen variant are kept.
        Map<UUID, Long> mainCap = new HashMap<>();
        Map<UUID, Integer> perVariantTotal = new HashMap<>();
        for (PieceRef p : all) {
            if (skipLocations.contains(p.locationId())) continue;
            perVariantTotal.merge(p.variantId(), 1, Integer::sum);
        }
        List<PieceRef> a = new ArrayList<>(), b = new ArrayList<>(), c = new ArrayList<>();
        Map<UUID, Integer> seen = new HashMap<>();
        for (PieceRef p : all) {
            if (skipLocations.contains(p.locationId())) continue;
            int n = seen.merge(p.variantId(), 1, Integer::sum);   // 1 = the variant's newest piece
            Integer keepN = sel == null ? null : sel.pieces().get(p.variantId());
            if (keepN == null) { b.add(p); continue; }
            int total = perVariantTotal.get(p.variantId());
            // Newest first: the first (total − keepN) pieces are beyond the oldest keepN.
            if (n <= total - keepN) a.add(p); else c.add(p);
        }
        List<PieceRef> ordered = new ArrayList<>(a.size() + b.size() + c.size());
        ordered.addAll(a);
        ordered.addAll(b);
        ordered.addAll(c);
        List<PieceRef> out = new ArrayList<>(ordered.size());
        for (PieceRef p : ordered) {
            if (p.locationId().equals(mainId)) {
                long cap = mainCap.computeIfAbsent(p.variantId(),
                    v -> Math.max(0, stock.getOrDefault(v, new VariantStockService.VariantStock(0, 0, 0)).available()));
                if (cap <= 0) continue;
                mainCap.put(p.variantId(), cap - 1);
            }
            out.add(p);
        }
        return out;
    }

    /** At execution: the decided candidates first, then every other holdable candidate as a spare (a race loser). */
    private List<PieceRef> candidatesWithSpares(UUID tenantId, Decision d, Entitlements.Limits limits, Selection sel) {
        if (d.hold().isEmpty()) return List.of();
        LinkedHashMap<String, PieceRef> out = new LinkedHashMap<>();
        for (PieceRef p : d.hold()) out.put(p.id(), p);
        for (PieceRef p : candidates(tenantId, d.archive(), sel)) out.putIfAbsent(p.id(), p);
        return new ArrayList<>(out.values());
    }

    // ── moves ───────────────────────────────────────────────────────────────────

    private boolean hold(InventoryLedger ledger, PieceRef p, UUID runId) {
        try {
            ledger.transition(p.id(), PieceStatus.AVAILABLE, PieceStatus.PLAN_HELD, "plan_hold", null,
                new TransitionContext(null, null, p.locationId(), null,
                    "{\"keep_run_id\":\"" + runId + "\",\"reason\":\"plan\"}"));
            return true;
        } catch (StateConflictException | PieceNotFoundException e) {
            // Another scan took it first — the next candidate is held instead.
            return false;
        }
    }

    private record Release(int pieces, int users, int locations) {}

    private Release release(UUID tenantId, Entitlements.Limits limits, UUID runId) {
        int reactivated = 0, unarchived = 0, released = 0;
        // Per dimension: decide() offers a release only in a dimension that isn't over its limit.
        Decision d = decide(tenantId, limits, null, null);
        for (UUID u : d.reactivate()) if (users.reactivateForPlan(u, runId)) reactivated++;
        for (UUID l : d.unarchive()) {
            unarchived += jdbc.update("UPDATE locations SET archived_at = NULL, archived_by = NULL, archive_reason = NULL "
                + "WHERE id = ? AND tenant_id = ? AND archive_reason = 'plan'", l, tenantId);
        }
        long room;
        if (d.releaseRoom() <= 0) room = 0;
        else if (limits.pieces() == null) room = Long.MAX_VALUE;
        else room = limits.pieces() - PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES);
        if (room <= 0) return new Release(0, reactivated, unarchived);
        UUID mainId = jdbc.query("SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
        List<Map<String, Object>> heldRows = jdbc.queryForList(
            "SELECT p.id::text AS id, p.current_location_id, " +
            "       (SELECT pe.metadata->>'keep_run_id' FROM piece_events pe WHERE pe.piece_id = p.id " +
            "          AND pe.tenant_id = p.tenant_id AND pe.to_status = 'plan_held'::piece_status " +
            "        ORDER BY pe.occurred_at DESC, pe.id DESC LIMIT 1) AS hold_run " +
            "FROM pieces p JOIN locations l ON l.id = p.current_location_id AND l.tenant_id = p.tenant_id " +
            "WHERE p.tenant_id = ? AND p.status = 'plan_held' AND l.archived_at IS NULL " +
            "ORDER BY p.created_at, p.id LIMIT ?", tenantId, (int) Math.min(room, 100_000));
        InventoryLedger ledger = new InventoryLedger(jdbc);
        for (Map<String, Object> h : heldRows) {
            String pieceId = (String) h.get("id");
            UUID holdRun = h.get("hold_run") == null ? null : UUID.fromString((String) h.get("hold_run"));
            if (releaseOne(ledger, tenantId, pieceId, (UUID) h.get("current_location_id"), holdRun, runId, mainId)) {
                released++;
            }
        }
        return new Release(released, reactivated, unarchived);
    }

    /** plan_held → available, and the +1 in Shopify only when this piece's hold reached it. */
    private boolean releaseOne(InventoryLedger ledger, UUID tenantId, String pieceId, UUID locationId, UUID holdRun,
                               UUID runId, UUID mainId) {
        try {
            ledger.transition(pieceId, PieceStatus.PLAN_HELD, PieceStatus.AVAILABLE, "plan_release", null,
                new TransitionContext(null, null, locationId, null,
                    "{\"keep_run_id\":\"" + holdRun + "\",\"release_run_id\":\"" + runId + "\"}"));
        } catch (StateConflictException | PieceNotFoundException e) {
            return false;
        }
        PlanHoldShopifySync.Release v = PlanHoldShopifySync.releaseVerdict(jdbc, tenantId, holdRun, pieceId);
        if (v == PlanHoldShopifySync.Release.PUSHED && mainId != null && inventory != null) {
            final UUID run = holdRun;
            afterCommit(() -> inventory.onPlanRelease(tenantId, pieceId, run, mainId));
        }
        return true;
    }

    // ── Free plan gate ──────────────────────────────────────────────────────────

    public record GateOutcome(UUID runId, int held, int released, int deactivated, int archived) {
        static final GateOutcome NOTHING = new GateOutcome(null, 0, 0, 0, 0);
    }

    /**
     * The Free plan gate's keep step, in the caller's transaction (FreeGates — confirm, the default at hide time, a
     * re-apply from Settings): every active user but {@code keepOwner} is signed out (plan), every live location but
     * {@code keepLocation} that isn't the main warehouse or the default is archived (plan) — busy or not: its
     * blockers are resolved first ({@link LocationBlockers}, 2026-12-10) —, every piece in {@code aside} and every
     * available piece at a location archived here is held, and a plan-held piece at {@code keepLocation} that is NOT in
     * {@code aside} is released (a changed choice). Shopify: only when {@code claimShopify} (hide time has passed) the
     * holds are claimed now ({@link PlanHoldShopifySync#claim}); otherwise Shopify is untouched until
     * {@link #claimGateHolds}. One billing_keep_runs row (trigger free_gate) per call; a repeated key does nothing.
     */
    public GateOutcome applyGate(UUID tenantId, String boundaryKey, UUID keepOwner, UUID keepLocation,
                                 Collection<String> aside, boolean claimShopify) {
        Set<UUID> users = new LinkedHashSet<>();
        if (keepOwner != null) users.add(keepOwner);
        Set<UUID> locations = new LinkedHashSet<>();
        if (keepLocation != null) locations.add(keepLocation);
        return applyGate(tenantId, boundaryKey, keepOwner, users, locations, aside, claimShopify, "free");
    }

    /**
     * The same keep step for any gate (paid plan gate, 2026-12-10): every active user outside {@code keepUsers} is
     * signed out, every live location outside {@code keepLocations} (not the main warehouse / default) archived with
     * its blockers resolved, plan-held pieces at the kept locations not in {@code aside} released. {@code keepOwner}
     * is the acting owner (LocationBlockers' actor). {@code planCode} is recorded on the run.
     */
    public GateOutcome applyGate(UUID tenantId, String boundaryKey, UUID keepOwner, Set<UUID> keepUsers,
                                 Set<UUID> keepLocations, Collection<String> aside, boolean claimShopify,
                                 String planCode) {
        if (com.traceability.billing.BillingRollout.exempt(tenantId)) return GateOutcome.NOTHING;
        lock(tenantId);
        UUID runId = upsertRun(tenantId, TRIGGER_FREE_GATE, boundaryKey, entitlements.effective(tenantId), "applied");
        if (runId == null) return GateOutcome.NOTHING;
        cancelOtherPending(tenantId, boundaryKey);
        int deactivated = 0, archived = 0, released = 0;
        for (UUID u : jdbc.queryForList("SELECT id FROM users WHERE tenant_id = ? AND active ORDER BY created_at",
                UUID.class, tenantId)) {
            if (keepUsers.contains(u)) continue;
            if (users.deactivateForPlan(u, runId)) deactivated++;
        }
        List<UUID> toArchive = new ArrayList<>();
        for (UUID l : jdbc.queryForList("SELECT l.id FROM locations l WHERE l.tenant_id = ? "
                + "AND l.archived_at IS NULL AND NOT l.is_fulfillment AND NOT l.is_default "
                + "ORDER BY l.created_at, l.id", UUID.class, tenantId)) {
            if (!keepLocations.contains(l)) toArchive.add(l);
        }
        LocationBlockers.Resolved resolved = blockers.resolve(jdbc, tenantId, toArchive, runId, TRIGGER_FREE_GATE,
            keepOwner);
        List<UUID> archivedIds = new ArrayList<>();
        for (UUID l : toArchive) {
            int n = jdbc.update("UPDATE locations SET archived_at = now(), archived_by = NULL, archive_reason = 'plan' "
                + "WHERE id = ? AND tenant_id = ? AND archived_at IS NULL", l, tenantId);
            archived += n;
            if (n > 0) archivedIds.add(l);
        }
        InventoryLedger ledger = new InventoryLedger(jdbc);
        Set<String> asideSet = new LinkedHashSet<>(aside);
        // Pieces a cancelled transfer put back at a location archived here are held with it.
        for (PieceRef p : toArchive.isEmpty() ? List.<PieceRef>of() : availableAt(tenantId, toArchive)) asideSet.add(p.id());
        List<String> heldIds = new ArrayList<>();
        if (!asideSet.isEmpty()) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, variant_id, current_location_id FROM pieces "
                + "WHERE tenant_id = ? AND status = 'available' AND id = ANY(?) ORDER BY created_at, id",
                tenantId, asideSet.toArray(new String[0]));
            for (Map<String, Object> r : rows) {
                PieceRef p = new PieceRef((String) r.get("id"), (UUID) r.get("variant_id"),
                    (UUID) r.get("current_location_id"));
                if (hold(ledger, p, runId)) heldIds.add(p.id());
            }
        }
        UUID mainId = jdbc.query("SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
        List<Map<String, Object>> heldHere = jdbc.queryForList(
            "SELECT p.id::text AS id, p.current_location_id, " +
            "       (SELECT pe.metadata->>'keep_run_id' FROM piece_events pe WHERE pe.piece_id = p.id " +
            "          AND pe.tenant_id = p.tenant_id AND pe.to_status = 'plan_held'::piece_status " +
            "        ORDER BY pe.occurred_at DESC, pe.id DESC LIMIT 1) AS hold_run " +
            "FROM pieces p WHERE p.tenant_id = ? AND p.status = 'plan_held' " +
            "  AND p.current_location_id = ANY(?::uuid[]) ORDER BY p.created_at, p.id", tenantId,
            com.traceability.billing.freegate.FreeGates.uuidArray(keepLocations));
        for (Map<String, Object> h : heldHere) {
            String pieceId = (String) h.get("id");
            if (asideSet.contains(pieceId)) continue;
            UUID holdRun = h.get("hold_run") == null ? null : UUID.fromString((String) h.get("hold_run"));
            if (releaseOne(ledger, tenantId, pieceId, (UUID) h.get("current_location_id"), holdRun, runId, mainId)) {
                released++;
            }
        }
        if (claimShopify && !heldIds.isEmpty()) holdSync.claim(jdbc, tenantId, runId, heldIds);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("plan_code", planCode);
        details.put("shopify", claimShopify ? "now" : "at_hide_time");
        if (!archivedIds.isEmpty()) details.put("archived_location_ids", ids(archivedIds));
        details.put("resolved", resolved.details());
        updateCounts(runId, tenantId, heldIds.size(), deactivated, archived, released, 0, 0, details);
        ledgerEvent(tenantId, "plan_keep_applied", runId, TRIGGER_FREE_GATE, heldIds.size(), deactivated, archived,
            new Release(released, 0, 0));
        log.info("free gate keep tenant={} run={} held={} released={} deactivated={} archived={} shopify={}", tenantId,
            runId, heldIds.size(), released, deactivated, archived, claimShopify ? "now" : "at_hide_time");
        return new GateOutcome(runId, heldIds.size(), released, deactivated, archived);
    }

    /** Paid plan gate — the default users kept: the owner, then PlanKeep's ranking, up to {@code limit} (null = all). */
    public List<UUID> defaultKeptUsers(UUID tenantId, UUID owner, Integer limit) {
        List<UUID> out = new ArrayList<>();
        for (Map<String, Object> r : rankedUsers(tenantId, null, owner)) {
            if (limit != null && out.size() >= limit) break;
            out.add((UUID) r.get("id"));
        }
        return out;
    }

    /** Paid plan gate — the default locations kept: main / default first, then the ranking, up to {@code limit}. */
    public List<UUID> defaultKeptLocations(UUID tenantId, Integer limit) {
        List<UUID> out = new ArrayList<>();
        for (Map<String, Object> r : rankedLocations(tenantId, null)) {
            if (limit != null && out.size() >= limit) break;
            out.add((UUID) r.get("id"));
        }
        return out;
    }

    /**
     * Hide time: every free_gate run that has no Shopify claim yet claims the pieces it still holds — one
     * {@link PlanHoldShopifySync#claim} per run (the −N goes out after commit). Caller's transaction. Returns the
     * pieces claimed (before Shopify's own per-piece exclusions).
     */
    public int claimGateHolds(UUID tenantId) {
        if (com.traceability.billing.BillingRollout.exempt(tenantId)) return 0;
        lock(tenantId);
        List<UUID> runs = jdbc.queryForList("SELECT r.id FROM billing_keep_runs r WHERE r.tenant_id = ? "
            + "AND r.trigger = 'free_gate' AND r.status = 'applied' AND NOT EXISTS (SELECT 1 FROM plan_hold_shopify_syncs s "
            + "WHERE s.tenant_id = r.tenant_id AND s.keep_run_id = r.id) ORDER BY r.created_at", UUID.class, tenantId);
        int claimed = 0;
        for (UUID run : runs) {
            List<String> pieces = jdbc.queryForList(
                "SELECT p.id FROM pieces p WHERE p.tenant_id = ? AND p.status = 'plan_held' AND " +
                "(SELECT pe.metadata->>'keep_run_id' FROM piece_events pe WHERE pe.piece_id = p.id " +
                "   AND pe.tenant_id = p.tenant_id AND pe.to_status = 'plan_held'::piece_status " +
                " ORDER BY pe.occurred_at DESC, pe.id DESC LIMIT 1) = ? ORDER BY p.created_at, p.id",
                String.class, tenantId, run.toString());
            if (pieces.isEmpty()) continue;
            holdSync.claim(jdbc, tenantId, run, pieces);
            claimed += pieces.size();
        }
        return claimed;
    }

    // ── arrival holds ───────────────────────────────────────────────────────────

    /**
     * 2026-12-10 — a piece came back good from a returning transfer (TransferService, same transaction, the Shopify
     * +1 decision already made as usual). When the transfer's destination is a location the plan archived, the piece
     * is held on arrival (available → plan_held) until an upgrade un-archives that location: a transfer that was
     * in transit, or a bazar Traced ended, when the keep step ran. The hold is its own keep run (key
     * {@code arrival:<transfer>:<piece>}, the trigger of the run that archived the location) so it gets its own
     * Shopify claim: now, unless the Free gate's hide time hasn't come (then {@link #claimGateHolds} claims it).
     * Untouched: a transfer INTO a kept location, or one whose destination was un-archived.
     */
    @Override
    public void arrivedGood(UUID tenantId, UUID transferId, String pieceId) {
        if (com.traceability.billing.BillingRollout.exempt(tenantId)) return;
        UUID dest = jdbc.query("SELECT t.destination_location_id FROM transfers t JOIN locations l "
                + "ON l.id = t.destination_location_id AND l.tenant_id = t.tenant_id "
                + "WHERE t.id = ? AND t.tenant_id = ? AND l.archived_at IS NOT NULL AND l.archive_reason = 'plan'",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, transferId, tenantId);
        if (dest == null) return;
        List<Map<String, Object>> parents = jdbc.queryForList("SELECT id, trigger FROM billing_keep_runs "
            + "WHERE tenant_id = ? AND status = 'applied' AND trigger <> 'upgrade' "
            + "AND jsonb_exists(details -> 'archived_location_ids', ?) ORDER BY created_at DESC, id DESC LIMIT 1",
            tenantId, dest.toString());
        if (parents.isEmpty()) {
            parents = jdbc.queryForList("SELECT id, trigger FROM billing_keep_runs WHERE tenant_id = ? AND status = 'applied' "
                + "AND trigger <> 'upgrade' AND archived_locations > 0 ORDER BY created_at DESC, id DESC LIMIT 1", tenantId);
        }
        if (parents.isEmpty()) {
            log.warn("plan keep arrival not held (no keep run archived the location) tenant={} transfer={}", tenantId,
                transferId);
            return;
        }
        UUID parent = (UUID) parents.get(0).get("id");
        String trigger = (String) parents.get(0).get("trigger");
        UUID runId = upsertRun(tenantId, trigger, "arrival:" + transferId + ":" + pieceId,
            entitlements.effective(tenantId), "applied");
        if (runId == null) return;
        Map<String, Object> p = jdbc.queryForMap("SELECT variant_id, current_location_id FROM pieces WHERE id = ? "
            + "AND tenant_id = ?", pieceId, tenantId);
        PieceRef ref = new PieceRef(pieceId, (UUID) p.get("variant_id"), (UUID) p.get("current_location_id"));
        if (!hold(new InventoryLedger(jdbc), ref, runId)) return;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("arrival", true);
        details.put("parent_run_id", parent.toString());
        details.put("transfer_id", transferId.toString());
        details.put("location_id", dest.toString());
        updateCounts(runId, tenantId, 1, 0, 0, 0, 0, 0, details);
        boolean shopifyNow = !TRIGGER_FREE_GATE.equals(trigger) || Boolean.TRUE.equals(jdbc.query(
            "SELECT shopify_applied_at IS NOT NULL FROM billing_free_gates WHERE tenant_id = ?",
            rs -> rs.next() ? rs.getBoolean(1) : null, tenantId));
        if (shopifyNow) holdSync.claim(jdbc, tenantId, runId, List.of(pieceId));
        log.info("plan keep held on arrival tenant={} transfer={} run={} shopify={}", tenantId, transferId, runId,
            shopifyNow ? "now" : "at_hide_time");
    }

    private static List<String> ids(List<UUID> ids) {
        return ids.stream().map(UUID::toString).toList();
    }

    // ── runs, selection, notices ────────────────────────────────────────────────

    private void lock(UUID tenantId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":plan-keep");
        for (String dim : PlanUsage.DIMENSIONS) {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":" + dim + "-limit");
        }
    }

    private void cancelOtherPending(UUID tenantId, String boundaryKey) {
        jdbc.update("UPDATE billing_keep_runs SET status = 'cancelled' "
            + "WHERE tenant_id = ? AND status = 'pending' AND boundary_key <> ?", tenantId, boundaryKey);
    }

    private void closePending(UUID tenantId, String boundaryKey) {
        jdbc.update("UPDATE billing_keep_runs SET status = 'applied', applied_at = now() "
            + "WHERE tenant_id = ? AND boundary_key = ? AND status = 'pending'", tenantId, boundaryKey);
    }

    private UUID upsertRun(UUID tenantId, String trigger, String boundaryKey, Entitlements.Effective target,
                           String status) {
        Map<String, Object> sub = jdbc.queryForList(
            "SELECT plan_code, interval, plan_version FROM billing_subscriptions WHERE tenant_id = ?", tenantId)
            .stream().findFirst().orElse(Map.of());
        String code = target.planCode() != null ? target.planCode() : (String) sub.getOrDefault("plan_code", "free");
        String interval = (String) sub.getOrDefault("interval", "month");
        Object version = sub.getOrDefault("plan_version", 1);
        List<UUID> ids = jdbc.queryForList("""
                INSERT INTO billing_keep_runs (tenant_id, trigger, boundary_key, due_at, plan_code, plan_interval,
                                               plan_version, status, applied_at)
                VALUES (?, ?, ?, now(), ?, ?, ?, ?, now())
                ON CONFLICT (tenant_id, boundary_key) DO UPDATE SET status = EXCLUDED.status, applied_at = now()
                 WHERE billing_keep_runs.status = 'pending'
                RETURNING id
                """, UUID.class, tenantId, trigger, boundaryKey, code, interval == null ? "month" : interval,
            ((Number) (version == null ? 1 : version)).intValue(), status);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private void updateCounts(UUID runId, UUID tenantId, int held, int deactivated, int archived, int released,
                              int reactivated, int unarchived, Map<String, Object> details) {
        jdbc.update("""
                UPDATE billing_keep_runs SET held_pieces = ?, deactivated_users = ?, archived_locations = ?,
                       released_pieces = ?, reactivated_users = ?, unarchived_locations = ?, details = ?::jsonb
                 WHERE id = ? AND tenant_id = ?
                """, held, deactivated, archived, released, reactivated, unarchived, json(details), runId, tenantId);
    }

    private void ledgerEvent(UUID tenantId, String type, UUID runId, String trigger, int held, int deactivated,
                             int archived, Release r) {
        UUID subId = jdbc.query("SELECT id FROM billing_subscriptions WHERE tenant_id = ?",
            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
        if (subId == null) return;
        ObjectNode det = JSON.createObjectNode();
        det.put("keep_run_id", runId.toString());
        det.put("trigger", trigger);
        det.put("held_pieces", held);
        det.put("deactivated_users", deactivated);
        det.put("archived_locations", archived);
        det.put("released_pieces", r.pieces());
        det.put("reactivated_users", r.users());
        det.put("unarchived_locations", r.locations());
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
            + "VALUES (?, ?, ?, 'system', ?::jsonb)", tenantId, subId, type, det.toString());
    }

    /** The owner's choice for this boundary; a choice made for another boundary is ignored. */
    public Selection selection(UUID tenantId, String boundaryKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT user_ids, location_ids, pieces::text AS pieces, chosen_by, chosen_at FROM billing_keep_selections "
            + "WHERE tenant_id = ? AND boundary_key = ?", tenantId, boundaryKey);
        // Free plan gate's keep picker (shared with Settings › Billing): when the owner picked pieces there, its
        // kept count per variant is THE piece choice (KeepPieceRules — never re-derived here).
        Map<UUID, Integer> picker = com.traceability.billing.freegate.KeepPieceRules.anyChoice(jdbc, tenantId)
            ? com.traceability.billing.freegate.KeepPieceRules.plan(jdbc, tenantId, 0).keptByVariant() : null;
        if (rows.isEmpty()) {
            if (picker == null) return null;
            Instant at = jdbc.queryForObject("SELECT COALESCE((SELECT updated_at FROM billing_keep_piece_choices "
                + "WHERE tenant_id = ?), now())", Timestamp.class, tenantId).toInstant();
            return new Selection(new LinkedHashSet<>(), new LinkedHashSet<>(), picker, null, at);
        }
        Map<String, Object> r = rows.get(0);
        Map<UUID, Integer> pieces = new LinkedHashMap<>();
        try {
            JSON.readTree((String) r.get("pieces")).fields().forEachRemaining(e -> {
                try { pieces.put(UUID.fromString(e.getKey()), Math.max(0, e.getValue().asInt())); }
                catch (IllegalArgumentException ignored) { /* not a variant id — ignored */ }
            });
        } catch (Exception e) {
            log.warn("plan keep: selection unreadable tenant={} — default rule", tenantId);
            return null;
        }
        return new Selection(uuidSet(r.get("user_ids")), uuidSet(r.get("location_ids")),
            picker != null ? picker : pieces, (UUID) r.get("chosen_by"), instant(r.get("chosen_at")));
    }

    private static Set<UUID> uuidSet(Object arr) {
        Set<UUID> out = new LinkedHashSet<>();
        try {
            if (arr instanceof java.sql.Array a) {
                for (Object o : (Object[]) a.getArray()) if (o != null) out.add((UUID) o);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    private void noticeHeld(UUID tenantId, UUID runId, String planCode, int held, int deactivated, int archived,
                            Map<UUID, Integer> heldByVariant) {
        ObjectNode p = JSON.createObjectNode();
        p.put("plan_code", planCode);
        p.put("held_pieces", held);
        p.put("deactivated_users", deactivated);
        p.put("archived_locations", archived);
        ArrayNode variants = p.putArray("variants");
        heldByVariant.entrySet().stream()
            .sorted(Map.Entry.<UUID, Integer>comparingByValue().reversed()).limit(20)
            .forEach(e -> variants.addObject().put("name", variantName(e.getKey())).put("count", e.getValue()));
        if (heldByVariant.size() > 20) p.put("more_variants", heldByVariant.size() - 20);
        notices.queue(tenantId, "pieces_held", runId.toString(), mode(), p);
    }

    private void noticeRestored(UUID tenantId, UUID runId, String planCode, Release r) {
        ObjectNode p = JSON.createObjectNode();
        p.put("plan_code", planCode);
        p.put("released_pieces", r.pieces());
        p.put("reactivated_users", r.users());
        p.put("unarchived_locations", r.locations());
        notices.queue(tenantId, "plan_restored", runId.toString(), mode(), p);
    }

    /** Reminder before a boundary (PlanKeepJob): only when something would be put aside. */
    public boolean remind(UUID tenantId, String boundaryKey, Entitlements.Effective target, Instant at, String which) {
        Decision d = decide(tenantId, target.limits(), selection(tenantId, boundaryKey), null);
        if (!d.anyHold()) return false;
        ObjectNode p = JSON.createObjectNode();
        p.put("plan_code", target.planCode());
        p.put("at", at.toString());
        p.put("hold_pieces", d.holdCount());
        p.put("deactivate_users", d.deactivate().size());
        p.put("archive_locations", d.archive().size());
        return notices.queue(tenantId, "keep_reminder", boundaryKey + ":" + which, mode(), p) != null;
    }

    String variantName(UUID variantId) {
        return jdbc.query("SELECT pr.title, v.title FROM variants v JOIN products pr ON pr.id = v.product_id "
                + "WHERE v.id = ?", rs -> {
            if (!rs.next()) return "";
            String product = rs.getString(1), variant = rs.getString(2);
            return variant == null || variant.isBlank() || "Default Title".equals(variant)
                ? String.valueOf(product) : product + " — " + variant;
        }, variantId);
    }

    private String mode() {
        KashierProvider k = kashier == null ? null : kashier.getIfAvailable();
        if (k == null || !k.available()) return "live";
        return k.config().mode().name().toLowerCase(Locale.ROOT);
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private static String json(Object o) {
        try { return JSON.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static void afterCommit(Runnable r) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) { r.run(); return; }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try { r.run(); } catch (RuntimeException e) { log.warn("plan release +1 enqueue failed: {}", e.toString()); }
            }
        });
    }
}
