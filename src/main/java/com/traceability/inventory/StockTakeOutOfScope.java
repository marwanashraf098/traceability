package com.traceability.inventory;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Stock take "Out of scope" reasons + open transfers at a location (ClickUp 123ru7v3w65, S1). READ-ONLY — no ledger
 * write, no Shopify write. Called from the scan only on classify()'s {@code out_of_scope} fall-through, from the
 * review's out_of_scope rows, and for the open-time warning. It never changes a classification: "arrived during the
 * count" stays {@link StockTakeDrift}'s, "physically present" stays {@link StockTakeService#PHYSICALLY_PRESENT_STATUSES_SQL}.
 *
 * <p>ONE definition of "this piece is on a transfer coming INTO / going OUT of a location" ({@link #inboundSql} /
 * {@link #outboundSql}), shared by the scan reason and the warning:
 * <ul>
 *   <li>the piece's open transfer row = its {@code transfer_pieces} row with no outcome on a transfer still
 *       preparing / sent / reconciling (latest by created_at, id);</li>
 *   <li><b>inbound</b>: a bring-back (relocate_return) to the location, any open status; or a send-out-and-back
 *       (round_trip) that LEFT the location and is sent / reconciling — on its way back;</li>
 *   <li><b>outbound</b>: a transfer still preparing whose piece left from the location — scanned out but not sent,
 *       so possibly still on the shelf.</li>
 * </ul>
 *
 * <p>Reason precedence: ON_TRANSFER_* &gt; LEFT_CUSTODY / WRITTEN_OFF &gt; MOVED_AWAY &gt; OTHER_LOCATION &gt;
 * OTHER_VARIANT; nothing fits → no reason (the screen shows today's "Out of scope").
 */
final class StockTakeOutOfScope {

    private StockTakeOutOfScope() {}

    static final String ON_TRANSFER_INBOUND = "ON_TRANSFER_INBOUND";
    static final String ON_TRANSFER_OUTBOUND = "ON_TRANSFER_OUTBOUND";
    static final String LEFT_CUSTODY = "LEFT_CUSTODY";
    static final String WRITTEN_OFF = "WRITTEN_OFF";
    static final String MOVED_AWAY = "MOVED_AWAY";
    static final String OTHER_LOCATION = "OTHER_LOCATION";
    static final String OTHER_VARIANT = "OTHER_VARIANT";

    /** Statuses of a piece that left Traced custody for a customer / courier / off-book sale. */
    static final Set<String> LEFT_CUSTODY_STATUSES = Set.of("sold", "delivered", "with_courier", "return_in_transit");
    /** Terminal write-offs (lost has its own classification: unexpected_resurfaced). */
    static final Set<String> WRITTEN_OFF_STATUSES = Set.of("destroyed", "voided");
    /** Physically somewhere: the present statuses, plus a piece out on a transfer that isn't in/out of this location. */
    private static final Set<String> SOMEWHERE_STATUSES = Set.of("available", "damaged", "on_hold", "reserved", "packed",
        "awaiting_pickup", "return_pending_inspection", "out_on_transfer");

    /** The piece {@code p}'s open transfer row (alias {@code ot}): transfer_id, transfer_mode, transfer_status,
     *  from_location_id, source_location_id, destination_location_id, transfer_created_at. */
    private static String openTransferLateral(String p) {
        return "LEFT JOIN LATERAL ( " +
            "  SELECT t.id AS transfer_id, t.transfer_mode, t.status AS transfer_status, tp.from_location_id, " +
            "         t.source_location_id, t.destination_location_id, t.created_at AS transfer_created_at " +
            "  FROM transfer_pieces tp JOIN transfers t ON t.id = tp.transfer_id AND t.tenant_id = tp.tenant_id " +
            "  WHERE tp.piece_id = " + p + ".id AND tp.tenant_id = " + p + ".tenant_id AND tp.outcome IS NULL " +
            "    AND t.status IN ('preparing', 'sent', 'reconciling') " +
            "  ORDER BY tp.created_at DESC, tp.id DESC LIMIT 1) ot ON " + p + ".status = 'out_on_transfer' ";
    }

    /** Inbound to location {@code loc} (an SQL expression), over alias {@code ot}. */
    static String inboundSql(String loc) {
        return "((ot.transfer_mode = 'relocate_return' AND ot.destination_location_id = " + loc + ") " +
            " OR (ot.transfer_mode = 'round_trip' AND ot.transfer_status IN ('sent', 'reconciling') " +
            "     AND ot.from_location_id = " + loc + "))";
    }

    /** Outbound from location {@code loc}: scanned out, not sent yet. */
    static String outboundSql(String loc) {
        return "(ot.transfer_status = 'preparing' AND ot.transfer_mode <> 'relocate_return' " +
            " AND ot.from_location_id = " + loc + ")";
    }

    /** Where the piece's NEXT move takes it from / to (inbound round trip: from its destination back to where it left). */
    private static String fromIdSql(String loc) {
        return "(CASE WHEN ot.transfer_mode = 'relocate_return' THEN COALESCE(ot.source_location_id, ot.from_location_id) " +
            "      WHEN " + inboundSql(loc) + " THEN ot.destination_location_id ELSE ot.from_location_id END)";
    }

    private static String toIdSql(String loc) {
        return "(CASE WHEN ot.transfer_mode = 'round_trip' AND " + inboundSql(loc) + " THEN ot.from_location_id " +
            "      ELSE ot.destination_location_id END)";
    }

    private static final String REASON_SQL =
        "SELECT p.status::text AS status, p.current_location_id, cl.name AS current_location_name, " +
        "       sess.location_id, " +
        "       (sess.scope_type = 'variant_subset' AND NOT EXISTS (SELECT 1 FROM stock_take_scope_variants sv " +
        "          WHERE sv.session_id = sess.id AND sv.tenant_id = sess.tenant_id AND sv.variant_id = p.variant_id)) AS other_variant, " +
        "       ot.transfer_id, ot.transfer_mode, ot.transfer_status, " +
        "       COALESCE(" + inboundSql("sess.location_id") + ", false) AS inbound, " +
        "       COALESCE(" + outboundSql("sess.location_id") + ", false) AS outbound, " +
        "       (SELECT name FROM locations fl WHERE fl.id = " + fromIdSql("sess.location_id") + " AND fl.tenant_id = sess.tenant_id) AS from_name, " +
        "       (SELECT name FROM locations tl WHERE tl.id = " + toIdSql("sess.location_id") + " AND tl.tenant_id = sess.tenant_id) AS to_name " +
        "FROM stock_take_sessions sess " +
        "JOIN pieces p ON p.tenant_id = sess.tenant_id AND p.id = ? " +
        "LEFT JOIN locations cl ON cl.id = p.current_location_id AND cl.tenant_id = p.tenant_id " +
        openTransferLateral("p") +
        "WHERE sess.id = ? AND sess.tenant_id = ?";

    /**
     * Why an out_of_scope piece isn't in this count: {@code reason} plus, by reason, {@code pieceStatus} (LEFT_CUSTODY /
     * WRITTEN_OFF), {@code locationName} (MOVED_AWAY / OTHER_LOCATION) or {@code transfer} (ON_TRANSFER_*). Empty when
     * nothing fits. Raw status / names only — the screen labels them. Caller's transaction + tenant context.
     */
    static Map<String, Object> reasonFor(JdbcTemplate jdbc, UUID tenantId, UUID sessionId, String pieceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(REASON_SQL, pieceId, sessionId, tenantId);
        Map<String, Object> out = new LinkedHashMap<>();
        if (rows.isEmpty()) return out;
        Map<String, Object> r = rows.get(0);
        String status = (String) r.get("status");
        UUID loc = (UUID) r.get("location_id");
        UUID current = (UUID) r.get("current_location_id");
        String currentName = (String) r.get("current_location_name");
        boolean inbound = Boolean.TRUE.equals(r.get("inbound"));
        boolean outbound = Boolean.TRUE.equals(r.get("outbound"));

        if (r.get("transfer_id") != null && (inbound || outbound)) {
            out.put("reason", inbound ? ON_TRANSFER_INBOUND : ON_TRANSFER_OUTBOUND);
            Map<String, Object> transfer = new LinkedHashMap<>();
            transfer.put("id", r.get("transfer_id"));
            transfer.put("mode", r.get("transfer_mode"));
            transfer.put("status", r.get("transfer_status"));
            transfer.put("from", r.get("from_name"));
            transfer.put("to", r.get("to_name"));
            // S2 will offer "receive this piece" only while the transfer is being received (scan-back).
            transfer.put("canReceivePiece", "reconciling".equals(r.get("transfer_status")));
            out.put("transfer", transfer);
        } else if (LEFT_CUSTODY_STATUSES.contains(status)) {
            out.put("reason", LEFT_CUSTODY);
            out.put("pieceStatus", status);
        } else if (WRITTEN_OFF_STATUSES.contains(status)) {
            out.put("reason", WRITTEN_OFF);
            out.put("pieceStatus", status);
        } else if ("transferred_out".equals(status) && currentName != null) {
            out.put("reason", MOVED_AWAY);
            out.put("locationName", currentName);
        } else if (SOMEWHERE_STATUSES.contains(status) && current != null && !current.equals(loc) && currentName != null) {
            out.put("reason", OTHER_LOCATION);
            out.put("locationName", currentName);
        } else if (Boolean.TRUE.equals(r.get("other_variant"))) {
            out.put("reason", OTHER_VARIANT);
        }
        return out;
    }

    /**
     * Open transfers with pieces in scope coming INTO or going OUT of {@code locationId} (variantIds null = every
     * variant), grouped per transfer, newest first: id, mode, status, direction (inbound | outbound), from, to,
     * pieceCount. Information only — never blocks opening. Caller's transaction + tenant context.
     */
    static List<Map<String, Object>> openTransfers(JdbcTemplate jdbc, UUID tenantId, UUID locationId, List<UUID> variantIds) {
        String sql =
            "SELECT ot.transfer_id, ot.transfer_mode, ot.transfer_status, ot.transfer_created_at, " +
            "       CASE WHEN " + inboundSql("l.id") + " THEN 'inbound' ELSE 'outbound' END AS direction, " +
            "       (SELECT name FROM locations fl WHERE fl.id = " + fromIdSql("l.id") + " AND fl.tenant_id = l.tenant_id) AS from_name, " +
            "       (SELECT name FROM locations tl WHERE tl.id = " + toIdSql("l.id") + " AND tl.tenant_id = l.tenant_id) AS to_name, " +
            "       COUNT(*)::int AS piece_count " +
            "FROM locations l " +
            "JOIN pieces p ON p.tenant_id = l.tenant_id AND p.status = 'out_on_transfer' " +
            openTransferLateral("p") +
            "WHERE l.id = ? AND l.tenant_id = ? AND ot.transfer_id IS NOT NULL " +
            (variantIds == null ? "" : "AND p.variant_id = ANY(?::uuid[]) ") +
            "  AND (" + inboundSql("l.id") + " OR " + outboundSql("l.id") + ") " +
            "GROUP BY l.id, ot.transfer_id, ot.transfer_mode, ot.transfer_status, ot.transfer_created_at, 5, 6, 7 " +
            "ORDER BY ot.transfer_created_at DESC, ot.transfer_id DESC";
        Object[] args = variantIds == null ? new Object[] { locationId, tenantId }
            : new Object[] { locationId, tenantId, variantIds.toArray(new UUID[0]) };
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(sql, args)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("transfer_id"));
            m.put("mode", r.get("transfer_mode"));
            m.put("status", r.get("transfer_status"));
            m.put("direction", r.get("direction"));
            m.put("from", r.get("from_name"));
            m.put("to", r.get("to_name"));
            m.put("pieceCount", r.get("piece_count"));
            out.add(m);
        }
        return out;
    }
}
