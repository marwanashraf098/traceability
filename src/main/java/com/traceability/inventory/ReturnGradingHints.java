package com.traceability.inventory;

import com.traceability.portal.ReplacementRule;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Defect replacement S5 (approved 2026-11-28) — THE two grading rules of Scan returns (never re-derive them):
 *
 * <ul>
 *   <li><b>D1 — a damaged replacement:</b> the scan was attributed to an item of a REPLACEMENT request
 *       ({@code return_requests.exchange_kind = 'replacement'}) whose reason is {@code damaged}. Damaged is the primary
 *       action; Restock needs a confirm. {@code wrong_item} and every swap: unchanged.</li>
 *   <li><b>D2 — the outgoing piece of a live exchange:</b> {@link #outgoing} — the piece's live allocation is on an
 *       {@code internal:exchange:} order NAMED as a replacement (an exchanges row's outbound_order_id, or an exchange
 *       request's replacement_order_id — Step 5a's naming), and that exchange is live (its request approved /
 *       pickup_booked / received; a dashboard exchange with no request: its exchanges row not return_received /
 *       reconciled / cancelled / dismissed). Every exchange kind — portal swap and replacement, dashboard, other
 *       courier, Lookup. Shopify-native exchanges ({@code internal:shopify-exchange:}) are NOT covered (follow-up).
 *       Decided ONCE, at the scan, before anything moves (ReturnSessionService.scanPiece), and recorded on the scan's
 *       {@code return_received} piece event as {@code metadata.outgoing_exchange} {order_id, request_id, exchange_id,
 *       delivered}; every reader (the session's rows, the restock confirm, the alert) reads that record. A scan the
 *       request rules attributed to a request (a genuine return of the replacement) is never one.
 *       {@code delivered} = the replacement's newest forward leg was 'delivered' at the scan (Bosta reported the
 *       doorstep swap, or Shopify / Mark delivered for another courier): only then is Restock confirmed and the alert
 *       {@code exchange_replacement_returned} raised; with the courier / returning / returned → the warning only.</li>
 * </ul>
 *
 * The confirm is enforced by the backend ({@link #confirmRequired}): a restock without {@code confirm} answers
 * 409 RESTOCK_CONFIRM_REQUIRED, details.reason {@link #REASON_REPLACEMENT_DAMAGED} | {@link #REASON_OUTGOING}. Damaged,
 * mismatch and every other restock are unchanged. The {@code unexpected} flag is never set by these rules.
 *
 * Not a bean (the UntrackedUnitLinks pattern): every method takes the caller's JdbcTemplate, so it joins the caller's
 * transaction and works on an app_user connection. Never names the {@code orders} table.
 */
public final class ReturnGradingHints {

    private ReturnGradingHints() {}

    public static final String REASON_REPLACEMENT_DAMAGED = "replacement_damaged";
    public static final String REASON_OUTGOING = "outgoing_exchange_piece";
    /** The key on the scan's return_received piece event. */
    public static final String META_KEY = "outgoing_exchange";

    /** A live exchange request: its replacement hasn't been settled. */
    public static final String REQUEST_LIVE_SQL = "rr.status::text IN ('approved', 'pickup_booked', 'received')";
    /** A dashboard exchange (no request) that is still in progress. */
    public static final String EXCHANGE_LIVE_SQL = "x.status NOT IN ('return_received', 'reconciled', 'cancelled', 'dismissed')";

    /** What a scan of an exchange's outgoing piece recorded. */
    public record Outgoing(UUID replacementOrderId, UUID requestId, UUID exchangeId, boolean delivered) {

        /** The piece-event metadata fragment (without braces around the whole meta): {@code "outgoing_exchange":{…}}. */
        public String metaFragment() {
            return "\"" + META_KEY + "\":{\"order_id\":\"" + replacementOrderId + "\"" +
                (requestId == null ? "" : ",\"request_id\":\"" + requestId + "\"") +
                (exchangeId == null ? "" : ",\"exchange_id\":\"" + exchangeId + "\"") +
                ",\"delivered\":" + delivered + "}";
        }
    }

    /**
     * D2 — is {@code pieceId} (about to be scanned back) the outgoing piece of a live exchange? Null when not. Read
     * BEFORE the scan moves anything (the G3 return marking would turn a delivered generic leg into 'returned').
     */
    public static Outgoing outgoing(JdbcTemplate jdbc, UUID tenantId, String pieceId) {
        List<Outgoing> rows = jdbc.query(
            "SELECT o.id AS order_id, rr.id AS request_id, x.id AS exchange_id, " +
            "       EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = o.id AND s.tenant_id = o.tenant_id " +
            "               AND " + OrderLineFreeze.newestForwardLegSql("s") + " AND s.internal_state = 'delivered') AS delivered " +
            "FROM allocations a " +
            "JOIN order_items oi ON oi.id = a.order_item_id AND oi.tenant_id = a.tenant_id " +
            "JOIN merchant_orders o ON o.id = oi.order_id AND o.tenant_id = a.tenant_id " +
            "LEFT JOIN exchanges x ON x.outbound_order_id = o.id AND x.tenant_id = o.tenant_id " +
            "LEFT JOIN return_requests rr ON rr.tenant_id = o.tenant_id AND rr.type = 'exchange' " +
            "       AND (rr.replacement_order_id = o.id OR rr.id = x.return_request_id) " +
            "WHERE a.piece_id = ? AND a.tenant_id = ? AND a.status IN ('active', 'packed') " +
            "  AND o.external_id LIKE 'internal:exchange:%' " +
            "  AND ((rr.id IS NOT NULL AND " + REQUEST_LIVE_SQL + ") " +
            "    OR (rr.id IS NULL AND x.id IS NOT NULL AND " + EXCHANGE_LIVE_SQL + ")) " +
            "ORDER BY a.allocated_at DESC LIMIT 1",
            (rs, i) -> new Outgoing(rs.getObject("order_id", UUID.class), rs.getObject("request_id", UUID.class),
                rs.getObject("exchange_id", UUID.class), rs.getBoolean("delivered")),
            pieceId, tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The scan's return_received event of {@code pieceId} in {@code sessionId} — its outgoing_exchange record, if any. */
    private static final String SCAN_EVENT_SQL =
        "SELECT pe.metadata->'" + META_KEY + "' AS ox FROM piece_events pe " +
        "WHERE pe.piece_id = ? AND pe.tenant_id = ? AND pe.event_type = 'return_received' " +
        "  AND pe.metadata->>'session_id' = ? AND (pe.metadata->'" + META_KEY + "') IS NOT NULL " +
        "ORDER BY pe.occurred_at DESC LIMIT 1";

    /**
     * The session row's {@code outgoingExchange} hint (null when the scan recorded none): replacement order number,
     * the original order number, the request reference (none for a dashboard exchange), {@code confirmRequired}
     * (= delivered) and {@code courier} ('bosta' | 'other' — the replacement's newest forward leg, for the wording).
     */
    public static Map<String, Object> outgoingHint(JdbcTemplate jdbc, UUID tenantId, UUID sessionId, String pieceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "WITH ox AS (" + SCAN_EVENT_SQL + ") " +
            "SELECT (ox.ox->>'delivered')::boolean AS delivered, " +
            "       (SELECT mo.number FROM merchant_orders mo WHERE mo.id = (ox.ox->>'order_id')::uuid AND mo.tenant_id = ?) AS replacement_number, " +
            "       rr.reference, " +
            "       (SELECT s.provider FROM shipments s WHERE s.order_id = (ox.ox->>'order_id')::uuid AND s.tenant_id = ? " +
            "          AND " + OrderLineFreeze.newestForwardLegSql("s") + ") AS provider, " +
            "       (SELECT mo.number FROM merchant_orders mo WHERE mo.tenant_id = ? " +
            "          AND mo.id = COALESCE(rr.order_id, x.matched_order_id)) AS original_number " +
            "FROM ox " +
            "LEFT JOIN return_requests rr ON rr.id = (ox.ox->>'request_id')::uuid AND rr.tenant_id = ? " +
            "LEFT JOIN exchanges x ON x.id = (ox.ox->>'exchange_id')::uuid AND x.tenant_id = ?",
            pieceId, tenantId, sessionId.toString(), tenantId, tenantId, tenantId, tenantId, tenantId);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        Map<String, Object> hint = new LinkedHashMap<>();
        hint.put("orderNumber", r.get("replacement_number"));
        hint.put("originalOrderNumber", r.get("original_number"));
        hint.put("requestReference", r.get("reference"));
        hint.put("confirmRequired", Boolean.TRUE.equals(r.get("delivered")));
        // Who said "delivered": the replacement's newest forward leg — 'bosta' names Bosta, anything else "the courier".
        hint.put("courier", "bosta".equals(r.get("provider")) ? "bosta" : "other");
        return hint;
    }

    /**
     * D1 — the session row's {@code replacementDefect} hint: the scan's request item belongs to a replacement request
     * and its reason is damaged. Null otherwise (wrong_item, a swap, no request).
     */
    public static Map<String, Object> replacementDefectHint(JdbcTemplate jdbc, UUID tenantId, UUID requestItemId) {
        if (requestItemId == null) return null;
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT rr.reference FROM return_request_items ri " +
            "JOIN return_requests rr ON rr.id = ri.request_id AND rr.tenant_id = ri.tenant_id " +
            "WHERE ri.id = ? AND ri.tenant_id = ? AND rr.exchange_kind = ? AND ri.reason_code = 'damaged'",
            requestItemId, tenantId, ReplacementRule.KIND_REPLACEMENT);
        if (rows.isEmpty()) return null;
        Map<String, Object> hint = new LinkedHashMap<>();
        hint.put("reason", "damaged");
        hint.put("requestReference", rows.get(0).get("reference"));
        return hint;
    }

    /**
     * Which confirm a RESTOCK of this session item needs (null = none): {@link #REASON_REPLACEMENT_DAMAGED} or, when the
     * scan recorded a delivered outgoing piece, {@link #REASON_OUTGOING}.
     */
    public static String confirmRequired(JdbcTemplate jdbc, UUID tenantId, UUID sessionId, String pieceId) {
        List<UUID> item = jdbc.query(
            "SELECT request_item_id FROM return_session_items WHERE session_id = ? AND piece_id = ? AND tenant_id = ? " +
            "AND disposition = 'pending'",
            (rs, i) -> rs.getObject(1, UUID.class), sessionId, pieceId, tenantId);
        if (item.isEmpty()) return null;
        if (replacementDefectHint(jdbc, tenantId, item.get(0)) != null) return REASON_REPLACEMENT_DAMAGED;
        Boolean delivered = jdbc.query(
            "SELECT (q.ox->>'delivered')::boolean FROM (" + SCAN_EVENT_SQL + ") q",
            rs -> rs.next() ? (Boolean) rs.getObject(1) : null, pieceId, tenantId, sessionId.toString());
        return Boolean.TRUE.equals(delivered) ? REASON_OUTGOING : null;
    }

    /** 409 RESTOCK_CONFIRM_REQUIRED for {@code reason} (EN + AR). */
    public static ReturnSessionException confirmException(String reason) {
        boolean damaged = REASON_REPLACEMENT_DAMAGED.equals(reason);
        return new ReturnSessionException(ReturnSessionException.Code.RESTOCK_CONFIRM_REQUIRED,
            damaged
                ? "The customer said this item is damaged. Restock it anyway?"
                : "This is the new piece sent to the customer, not the one coming back. Restock it anyway?",
            damaged
                ? "قال العميل إن هذا المنتج تالف. هل تريد إعادته إلى المخزون على أي حال؟"
                : "هذه هي القطعة الجديدة التي أُرسلت إلى العميل، وليست القطعة المرتجعة. هل تريد إعادتها إلى المخزون على أي حال؟",
            HttpStatus.CONFLICT, Map.of("reason", reason));
    }
}
