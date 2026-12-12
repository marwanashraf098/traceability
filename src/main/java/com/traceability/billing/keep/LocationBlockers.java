package com.traceability.billing.keep;

import com.traceability.bazar.BazarEndService;
import com.traceability.inventory.TransferService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Plan keep (approved by Marawan 2026-12-10) — THE rule for "what keeps a location busy" and what Traced does about it
 * when the plan archives that location. Every keep step uses it: the Free plan gate (confirm, the default, a re-apply)
 * and a paid-plan boundary (PlanKeep.settle — a downgrade at the period end, a trial end, a past-due move to Free). A
 * busy location is never kept for being busy and never blocks: it is archived, and Traced resolves each blocker.
 * <ul>
 *   <li>{@link Kind#PREPARING_TRANSFER} — a transfer not yet sent, to or from the location: cancelled
 *       ({@link TransferService#cancelForPlan}); scanned pieces go back where they left from.</li>
 *   <li>{@link Kind#BAZAR_LIVE} — a running bazar there: ended ({@link BazarEndService#endForPlan}); unsold pieces stay
 *       out on its transfer and are held when scanned back.</li>
 *   <li>{@link Kind#BAZAR_DRAFT} — a draft bazar there: its transfer cancelled (pieces back) and the draft deleted.</li>
 *   <li>{@link Kind#IN_TRANSIT_TO} — a transfer already sent TO the location: untouched; its pieces can still be
 *       received and are held on arrival (PlanKeep.arrivedGood) until an upgrade un-archives the location.</li>
 *   <li>{@link Kind#IN_TRANSIT_FROM} — a transfer already sent FROM the location to a place that stays: untouched,
 *       received normally.</li>
 * </ul>
 * Every kind has an owner-facing sentence in English and Arabic ({@link #text}) and every kind but IN_TRANSIT_FROM an
 * automatic action ({@link #action}) — LocationBlockersCopyTest fails for a kind without both.
 */
@Service
public class LocationBlockers {

    private static final Logger log = LoggerFactory.getLogger(LocationBlockers.class);

    public enum Kind { PREPARING_TRANSFER, BAZAR_LIVE, BAZAR_DRAFT, IN_TRANSIT_TO, IN_TRANSIT_FROM }

    /** {@code other} = the other end of a transfer (or the bazar's name); {@code pieces} = pieces on it now. */
    public record Blocker(Kind kind, UUID locationId, String locationName, UUID transferId, UUID bazarId,
                          String other, long pieces) {}

    private final TransferService transfers;
    private final BazarEndService bazarEnd;

    public LocationBlockers(@Lazy TransferService transfers, @Lazy BazarEndService bazarEnd) {
        this.transfers = transfers;
        this.bazarEnd = bazarEnd;
    }

    // ── find ────────────────────────────────────────────────────────────────────

    /** The blockers of one location (live rows only; a deleted draft bazar or a closed / cancelled transfer is none). */
    public static List<Blocker> find(JdbcTemplate jdbc, UUID tenantId, UUID locationId) {
        List<Blocker> out = new ArrayList<>();
        String here = jdbc.query("SELECT name FROM locations WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString(1) : null, locationId, tenantId);
        for (Map<String, Object> b : jdbc.queryForList("""
                SELECT b.id, b.name, b.status, b.transfer_id,
                       (SELECT count(*) FROM transfer_pieces tp WHERE tp.transfer_id = b.transfer_id
                          AND tp.tenant_id = b.tenant_id AND tp.outcome IS NULL) AS pieces
                  FROM bazar_events b
                 WHERE b.tenant_id = ? AND b.location_id = ? AND b.deleted_at IS NULL AND b.status IN ('draft', 'live')
                 ORDER BY b.created_at, b.id
                """, tenantId, locationId)) {
            out.add(new Blocker("live".equals(b.get("status")) ? Kind.BAZAR_LIVE : Kind.BAZAR_DRAFT, locationId, here,
                (UUID) b.get("transfer_id"), (UUID) b.get("id"), (String) b.get("name"),
                ((Number) b.get("pieces")).longValue()));
        }
        for (Map<String, Object> t : jdbc.queryForList("""
                SELECT t.id, t.status, t.source_location_id, t.destination_location_id,
                       src.name AS source, dst.name AS destination,
                       (SELECT count(*) FROM transfer_pieces tp WHERE tp.transfer_id = t.id AND tp.tenant_id = t.tenant_id
                          AND tp.outcome IS NULL) AS pieces
                  FROM transfers t
                  LEFT JOIN locations src ON src.id = t.source_location_id AND src.tenant_id = t.tenant_id
                  LEFT JOIN locations dst ON dst.id = t.destination_location_id AND dst.tenant_id = t.tenant_id
                 WHERE t.tenant_id = ? AND (t.source_location_id = ? OR t.destination_location_id = ?)
                   AND t.status NOT IN ('closed', 'cancelled')
                   -- a draft / live bazar's own transfer is that bazar's blocker
                   AND NOT EXISTS (SELECT 1 FROM bazar_events b WHERE b.transfer_id = t.id AND b.tenant_id = t.tenant_id
                                     AND b.deleted_at IS NULL AND b.status IN ('draft', 'live')
                                     AND b.location_id = ?)
                 ORDER BY t.created_at, t.id
                """, tenantId, locationId, locationId, locationId)) {
            boolean to = locationId.equals(t.get("destination_location_id"));
            Kind kind = "preparing".equals(t.get("status")) ? Kind.PREPARING_TRANSFER
                : to ? Kind.IN_TRANSIT_TO : Kind.IN_TRANSIT_FROM;
            String other = (String) (to ? t.get("source") : t.get("destination"));
            out.add(new Blocker(kind, locationId, here, (UUID) t.get("id"), null, other,
                ((Number) t.get("pieces")).longValue()));
        }
        return out;
    }

    /**
     * The pieces physically at the location ({@link com.traceability.inventory.LocationOccupancy} — the same rule the
     * "Archive location" guard uses), shown next to its blockers as {@code piecesHere} (2026-12-12). Display only: the
     * plan's keep step never refuses for it.
     */
    public static long piecesHere(JdbcTemplate jdbc, UUID tenantId, UUID locationId) {
        return com.traceability.inventory.LocationOccupancy.count(jdbc, tenantId, locationId).pieces();
    }

    // ── copy ────────────────────────────────────────────────────────────────────

    /** The sentence shown on the location's row ("Archived — " / "Archived on <date> — " is the screen's). */
    public static String text(Blocker b, boolean arabic) {
        String other = b.other() == null ? (arabic ? "موقع آخر" : "another location") : b.other();
        long n = b.pieces();
        return switch (b.kind()) {
            case PREPARING_TRANSFER -> arabic
                ? "سيلغي Traced النقل قيد التجهيز مع " + other + " (" + n + " قطعة تعود إلى مكانها)."
                : "Traced will cancel the transfer being prepared with " + other + " (" + n + " "
                    + pieces(n) + " go back where they were).";
            case BAZAR_LIVE -> arabic
                ? "سينهي Traced البازار «" + other + "» — القطع غير المباعة تبقى هناك ومحجوزة."
                : "Traced will end the bazar “" + other + "” — unsold pieces stay there, held.";
            case BAZAR_DRAFT -> arabic
                ? "سيحذف Traced مسودة البازار «" + other + "» ويلغي نقلها (" + n + " قطعة تعود إلى مكانها)."
                : "Traced will delete the draft bazar “" + other + "” and cancel its transfer (" + n + " "
                    + pieces(n) + " go back where they were).";
            case IN_TRANSIT_TO -> arabic
                ? n + " قطعة في الطريق من " + other + " — يمكن استلامها لاحقًا وتبقى محجوزة حتى الترقية."
                : n + " " + pieces(n) + " on the way from " + other
                    + " can still be received — they stay held until you upgrade.";
            case IN_TRANSIT_FROM -> arabic
                ? n + " قطعة في الطريق من هنا إلى " + other + " — تُستلم كالمعتاد."
                : n + " " + pieces(n) + " on the way from here to " + other + " are received as normal.";
        };
    }

    /** The confirm step's line for what Traced does by itself (null for IN_TRANSIT_FROM: nothing to do). */
    public static String action(Blocker b, boolean arabic) {
        String other = b.other() == null ? (arabic ? "موقع آخر" : "another location") : b.other();
        long n = b.pieces();
        return switch (b.kind()) {
            case PREPARING_TRANSFER -> arabic
                ? "يلغي نقلًا واحدًا قيد التجهيز (" + n + " قطعة)"
                : "Cancels 1 transfer being prepared (" + n + " " + pieces(n) + ")";
            case BAZAR_LIVE -> arabic ? "ينهي البازار «" + other + "»" : "Ends bazar “" + other + "”";
            case BAZAR_DRAFT -> arabic
                ? "يحذف مسودة البازار «" + other + "» (" + n + " قطعة تعود)"
                : "Deletes draft bazar “" + other + "” (" + n + " " + pieces(n) + " go back)";
            case IN_TRANSIT_TO -> arabic
                ? "يحجز " + n + " قطعة في الطريق إلى " + b.locationName() + " عند استلامها"
                : "Holds " + n + " " + pieces(n) + " on the way to " + b.locationName() + " when they're received";
            case IN_TRANSIT_FROM -> null;
        };
    }

    private static String pieces(long n) { return n == 1 ? "piece" : "pieces"; }

    /** The JSON a screen gets for one blocker. */
    public static Map<String, Object> json(Blocker b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", b.kind().name().toLowerCase());
        if (b.transferId() != null) m.put("transferId", b.transferId().toString());
        if (b.bazarId() != null) m.put("bazarId", b.bazarId().toString());
        if (b.other() != null) m.put("name", b.other());
        m.put("pieces", b.pieces());
        m.put("textEn", text(b, false));
        m.put("textAr", text(b, true));
        return m;
    }

    /** The automatic actions over every blocker of {@code locations}, in order (none for IN_TRANSIT_FROM). */
    public static List<Map<String, Object>> actions(JdbcTemplate jdbc, UUID tenantId, Collection<UUID> locations) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (UUID l : locations) {
            for (Blocker b : find(jdbc, tenantId, l)) {
                if (action(b, false) == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", b.kind().name().toLowerCase());
                m.put("textEn", action(b, false));
                m.put("textAr", action(b, true));
                out.add(m);
            }
        }
        return out;
    }

    // ── resolve ─────────────────────────────────────────────────────────────────

    public record Resolved(int cancelledTransfers, int piecesBack, int endedBazars, int deletedDrafts) {
        public boolean anything() { return cancelledTransfers + endedBazars + deletedDrafts > 0; }
        Map<String, Object> details() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("cancelled_transfers", cancelledTransfers);
            m.put("pieces_back", piecesBack);
            m.put("ended_bazars", endedBazars);
            m.put("deleted_draft_bazars", deletedDrafts);
            return m;
        }
    }

    /**
     * Resolves every blocker of {@code locations} before they are archived, in the caller's transaction (tenant
     * context set): drafts deleted (their transfer cancelled), live bazars ended, preparing transfers cancelled.
     * In-transit transfers are left alone (held on arrival). {@code reason} = 'free_gate' | 'plan' (piece event
     * metadata); {@code owner} = the owner recorded as having deleted a draft bazar (deleted_by is required).
     */
    public Resolved resolve(JdbcTemplate jdbc, UUID tenantId, Collection<UUID> locations, UUID keepRunId, String reason,
                            UUID owner) {
        int cancelled = 0, back = 0, ended = 0, drafts = 0;
        for (UUID l : locations) {
            for (Blocker b : find(jdbc, tenantId, l)) {
                switch (b.kind()) {
                    case BAZAR_DRAFT -> {
                        if (b.transferId() != null) {
                            back += transfers.cancelForPlan(b.transferId(), reason, keepRunId);
                            cancelled++;
                        }
                        UUID by = owner != null ? owner : oldestOwner(jdbc, tenantId);
                        drafts += jdbc.update("UPDATE bazar_events SET deleted_at = now(), deleted_by = ?, updated_at = now() "
                            + "WHERE id = ? AND tenant_id = ? AND status = 'draft' AND deleted_at IS NULL",
                            by, b.bazarId(), tenantId);
                    }
                    case BAZAR_LIVE -> {
                        if (bazarEnd.endForPlan(b.bazarId())) ended++;
                        if (b.transferId() != null) {
                            int n = transfers.cancelForPlan(b.transferId(), reason, keepRunId);
                            back += n;
                        }
                    }
                    case PREPARING_TRANSFER -> {
                        back += transfers.cancelForPlan(b.transferId(), reason, keepRunId);
                        cancelled++;
                    }
                    case IN_TRANSIT_TO, IN_TRANSIT_FROM -> { }
                }
            }
        }
        Resolved r = new Resolved(cancelled, back, ended, drafts);
        if (r.anything()) {
            log.info("plan keep resolved blockers tenant={} run={} reason={} cancelled_transfers={} pieces_back={} "
                + "ended_bazars={} deleted_drafts={}", tenantId, keepRunId, reason, cancelled, back, ended, drafts);
        }
        return r;
    }

    private static UUID oldestOwner(JdbcTemplate jdbc, UUID tenantId) {
        return jdbc.query("SELECT id FROM users WHERE tenant_id = ? AND role = 'owner' ORDER BY active DESC, created_at "
            + "LIMIT 1", rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId);
    }
}
