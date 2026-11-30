package com.traceability.inventory;

import java.util.List;

/**
 * THE rule for pieces that moved or arrived while a stock take was open (ClickUp 123ru7v2cc0, approved 2026-11-30,
 * D1–D4). One definition, used by scan classification, reconciliation(), plan(), finalize and finalize's row lock —
 * never re-derive it.
 *
 * <ul>
 *   <li><b>receivedDuringCount</b> (D1): a piece with NO snapshot row for the session, physically present now
 *       ({@link StockTakeService#PHYSICALLY_PRESENT_STATUSES_SQL}) at the session's location, in scope (a variant_subset
 *       take: its variant is in stock_take_scope_variants), tagged (an untagged piece is never scanned — slice 7
 *       counts untagged pieces per variant from the snapshot), and with at least one piece event after opened_at that
 *       is not the stock take's own. The snapshot holds every present piece at the location at open (same
 *       transaction), so "not in the snapshot + present here now" is the proof of arrival; the event is a sanity
 *       guard only. Never written off, no Shopify call.</li>
 *   <li><b>changedSinceOpen</b> (D2): a snapshot piece with a piece event after opened_at that changed its status
 *       (from_status ≠ to_status — a round trip back to the same status counts), or that names a location other than
 *       the session's, or a piece no longer at the session's location. Never written off, no Shopify call — even
 *       when it is back in its status at open.</li>
 * </ul>
 *
 * Events that never count (both rules): the stock take's OWN events (metadata.session_id = this session: its Apply
 * damaged, its finalize, its place stickers) and {@link #IGNORED_EVENT_TYPES} — label reprints / binds, place moves
 * inside the location, return-unit links. Pure SQL fragments; the caller supplies the aliases.
 */
final class StockTakeDrift {

    private StockTakeDrift() {}

    /** Event types that never mean "moved": labels, place moves within a location, return-unit links. */
    static final List<String> IGNORED_EVENT_TYPES = List.of(
        "label_reprinted", "label_bound",
        "put_away", "place_moved", "place_cleared",
        "return_unit_linked", "return_unit_unlinked");

    private static final String IGNORED_SQL =
        "(" + String.join(", ", IGNORED_EVENT_TYPES.stream().map(t -> "'" + t + "'").toList()) + ")";

    /** A piece event of {@code piece} after {@code s}.opened_at that isn't the stock take's own or an ignored type. */
    private static String eventAfterOpen(String piece, String s, String extra) {
        return "EXISTS (SELECT 1 FROM piece_events dpe WHERE dpe.tenant_id = " + s + ".tenant_id " +
            "AND dpe.piece_id = " + piece + " AND dpe.created_at > " + s + ".opened_at " +
            "AND (dpe.metadata->>'session_id') IS DISTINCT FROM " + s + ".id::text " +
            "AND dpe.event_type NOT IN " + IGNORED_SQL + extra + ")";
    }

    /**
     * D2 for a snapshot row. {@code piece} = the piece id column, {@code liveLocation} = pieces.current_location_id,
     * {@code s} = a stock_take_sessions alias.
     */
    static String changedSinceOpenSql(String piece, String liveLocation, String s) {
        return "(" + liveLocation + " IS DISTINCT FROM " + s + ".location_id OR " +
            eventAfterOpen(piece, s,
                " AND (dpe.from_status IS DISTINCT FROM dpe.to_status " +
                "      OR (dpe.location_id IS NOT NULL AND dpe.location_id <> " + s + ".location_id))") + ")";
    }

    /** D1 for a pieces row {@code p} against session {@code s}. */
    static String receivedDuringCountSql(String p, String s) {
        return "(" + p + ".tenant_id = " + s + ".tenant_id AND " + p + ".current_location_id = " + s + ".location_id " +
            "AND " + p + ".status::text IN " + StockTakeService.PHYSICALLY_PRESENT_STATUSES_SQL + " " +
            "AND " + p + ".short_code IS NOT NULL " +
            "AND NOT EXISTS (SELECT 1 FROM stock_take_expected dse WHERE dse.session_id = " + s + ".id " +
            "                AND dse.tenant_id = " + s + ".tenant_id AND dse.piece_id = " + p + ".id) " +
            "AND (" + s + ".scope_type <> 'variant_subset' OR EXISTS (SELECT 1 FROM stock_take_scope_variants dsv " +
            "     WHERE dsv.session_id = " + s + ".id AND dsv.tenant_id = " + s + ".tenant_id AND dsv.variant_id = " + p + ".variant_id)) " +
            "AND " + eventAfterOpen(p + ".id", s, "") + ")";
    }

    /** The received-during-count piece ids of one session (params: session id, tenant id), in id order. */
    static final String RECEIVED_IDS_SQL =
        "SELECT p.id FROM stock_take_sessions s JOIN pieces p ON p.tenant_id = s.tenant_id " +
        "AND p.current_location_id = s.location_id " +
        "WHERE s.id = ? AND s.tenant_id = ? AND " + receivedDuringCountSql("p", "s") + " ORDER BY p.id";

    /** Is this one piece received during the count (params: session id, tenant id, piece id). */
    static final String IS_RECEIVED_SQL =
        "SELECT EXISTS (SELECT 1 FROM stock_take_sessions s JOIN pieces p ON p.tenant_id = s.tenant_id " +
        "WHERE s.id = ? AND s.tenant_id = ? AND p.id = ? AND " + receivedDuringCountSql("p", "s") + ")";
}
