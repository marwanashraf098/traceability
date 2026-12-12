package com.traceability.portal;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Returns → Shopify R4 (V287, approved 2026-12-08) — THE rules for "this Shopify line / fulfillment / replacement is a
 * Traced exchange": the replacement of a portal / Lookup exchange is the EXCHANGE LINE of the return Traced created in
 * Shopify, put aside at the Traced Main location from submit until Traced ships it (then Traced fulfils it in Shopify).
 * Every reader that must leave such a line alone asks here — never re-derive it.
 *
 * <ul>
 *   <li>{@link #tracedExchangeLineSql} — a Shopify order LineItem that is the exchange line of a Traced-created return
 *       (a hold row knows it, or a mirrored return Traced created carries it). Never counted as an order line
 *       (ingest stores quantity 0), never Shopify-native (ShopifyNativeExchange rule (b)), never in Main reconcile's
 *       "Shopify has not fulfilled" count.</li>
 *   <li>{@link #tracedExchangeFulfillmentSql} / {@link #isTracedExchangeFulfillment} — a Shopify fulfillment of the
 *       ORIGINAL order that only carries such lines (the fulfillment Traced creates at dispatch): never an extra parcel,
 *       never the original's generic leg, its tracking number is the replacement's.</li>
 *   <li>{@link #holdReplacementOrderSql} — the internal replacement order of a request whose hold cycle is live
 *       (any hold row not undone): Step 5a's −1 is skipped ({@link #SKIP_REASON}) — Shopify takes the unit out when
 *       Traced fulfils the exchange line (the eleventh named stock write); Main reconcile adds the unit back while that
 *       fulfilment hasn't happened.</li>
 *   <li>{@link #BLOCKER_EXCHANGE_FO_OPEN} — the return isn't closed / cancelled in Shopify while a hold row is neither
 *       fulfilled nor undone (Shopify's returnClose doesn't refuse while the FO is held).</li>
 * </ul>
 * Before V287 / with the switch off there are no hold rows and no Traced-created return carries an exchange line, so
 * every rule here is false — exactly today's behaviour.
 */
public final class ShopifyExchangeHoldRules {

    private ShopifyExchangeHoldRules() {}

    /** Step 5a skip reason for a replacement whose unit Shopify holds on the return's exchange line. */
    public static final String SKIP_REASON = "shopify_exchange_line";

    /** End blocker: an exchange fulfillment order of the return is neither fulfilled nor undone. */
    public static final String BLOCKER_EXCHANGE_FO_OPEN = "exchange_fo_open";

    /** Hold row states that end a unit's Shopify life (nothing left for Traced to do). */
    public static final Set<String> SETTLED_STATES = Set.of("fulfilled", "fulfilled_in_shopify", "undone");

    /** Hold row states in which Shopify still holds an unfulfilled exchange unit Traced put there. */
    public static final String OPEN_STATES_SQL = "('created', 'held', 'hold_failed', 'fulfil_failed', 'undo_failed')";

    /**
     * The LineItem gid expression {@code lineGid} of tenant {@code tenant} is a Traced exchange line. Aliases teh_ /
     * tel_ / ter_ (never nested in itself).
     */
    public static String tracedExchangeLineSql(String lineGid, String tenant) {
        return "(EXISTS (SELECT 1 FROM shopify_exchange_holds teh WHERE teh.tenant_id = " + tenant +
               "          AND teh.order_line_gid = " + lineGid + ") " +
               " OR EXISTS (SELECT 1 FROM shopify_exchange_lines tel " +
               "            JOIN shopify_returns ter ON ter.id = tel.return_id AND ter.tenant_id = tel.tenant_id " +
               "            WHERE tel.tenant_id = " + tenant + " AND " + lineGid + " = ANY(tel.order_line_gids) " +
               "              AND " + ShopifyReturnSyncRules.tracedCreatedSql("ter") + "))";
    }

    /**
     * The order_fulfillment_tracking row {@code ft} is a fulfillment Traced created for an exchange line (the hold row
     * names it), or its stored REST fulfillment carries only Traced exchange lines.
     */
    public static String tracedExchangeFulfillmentSql(String ft) {
        return "(EXISTS (SELECT 1 FROM shopify_exchange_holds tfh WHERE tfh.tenant_id = " + ft + ".tenant_id " +
               "          AND tfh.fulfillment_gid = 'gid://shopify/Fulfillment/' || " + ft + ".shopify_fulfillment_id) " +
               " OR EXISTS (SELECT 1 FROM merchant_orders tfo " +
               "   CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(tfo.raw->'fulfillments') = 'array' " +
               "        THEN tfo.raw->'fulfillments' ELSE '[]'::jsonb END) tff " +
               "   WHERE tfo.id = " + ft + ".order_id AND tfo.tenant_id = " + ft + ".tenant_id " +
               "     AND tff->>'id' = " + ft + ".shopify_fulfillment_id AND jsonb_typeof(tff->'line_items') = 'array' " +
               "     AND jsonb_array_length(tff->'line_items') > 0 " +
               "     AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(tff->'line_items') tfl WHERE NOT " +
               tracedExchangeLineSql("('gid://shopify/LineItem/' || (tfl->>'id'))", "tfo.tenant_id") + ")))";
    }

    /** Java form of {@link #tracedExchangeFulfillmentSql} for a REST fulfillment of an order being ingested. */
    public static boolean isTracedExchangeFulfillment(JdbcTemplate jdbc, UUID tenantId, JsonNode fulfillment) {
        String id = fulfillment.path("id").asText("");
        if (!id.isEmpty() && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM shopify_exchange_holds WHERE tenant_id = ? AND fulfillment_gid = ?)",
                Boolean.class, tenantId, "gid://shopify/Fulfillment/" + id))) {
            return true;
        }
        List<String> gids = new ArrayList<>();
        for (JsonNode li : fulfillment.path("line_items")) {
            String g = li.path("admin_graphql_api_id").asText("");
            if (g.isEmpty() && li.path("id").canConvertToLong()) g = "gid://shopify/LineItem/" + li.path("id").asLong();
            if (g.isEmpty()) return false;
            gids.add(g);
        }
        if (gids.isEmpty()) return false;
        for (String g : gids) {
            if (!isTracedExchangeLine(jdbc, tenantId, g)) return false;
        }
        return true;
    }

    /** Java form of {@link #tracedExchangeLineSql}. */
    public static boolean isTracedExchangeLine(JdbcTemplate jdbc, UUID tenantId, String lineGid) {
        if (lineGid == null) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT " + tracedExchangeLineSql("?::text", "?::uuid"), Boolean.class, tenantId, lineGid, tenantId, lineGid));
    }

    /**
     * The order {@code o} (alias) is the internal replacement of an exchange request whose hold cycle is live: a hold
     * row not undone — or (R4e) a held request whose Shopify return isn't created yet (a Lookup exchange handed to the
     * courier in the transaction that created it; a portal create still failing at dispatch): its exchange line is
     * created and fulfilled in Shopify later, so Step 5a's −1 must not go out now. Named by the request (G4b / Lookup,
     * {@code replacement_order_id}) or by its exchanges row (Bosta).
     */
    public static String holdReplacementOrderSql(String o) {
        return "EXISTS (SELECT 1 FROM return_requests hrr " +
               "  LEFT JOIN shopify_exchange_holds hrh ON hrh.request_id = hrr.id AND hrh.tenant_id = hrr.tenant_id " +
               "  WHERE hrr.tenant_id = " + o + ".tenant_id AND hrr.type = 'exchange' " +
               "    AND (hrh.state <> 'undone' OR (hrh.id IS NULL AND hrr.shopify_exchange_hold " +
               "         AND hrr.shopify_hold_released_at IS NULL)) " +
               "    AND (hrr.replacement_order_id = " + o + ".id " +
               "         OR EXISTS (SELECT 1 FROM exchanges hre WHERE hre.outbound_order_id = " + o + ".id " +
               "                    AND hre.tenant_id = " + o + ".tenant_id AND hre.return_request_id = hrr.id)))";
    }

    /**
     * The piece is (live path: active / packed; re-push: also released) allocated to a replacement order of a request
     * whose hold cycle is live — {@link #holdReplacementOrderSql}.
     */
    public static boolean isHoldReplacementPiece(JdbcTemplate jdbc, UUID tenantId, String pieceId, boolean includeReleased) {
        String statuses = includeReleased ? "('active', 'packed', 'released')" : "('active', 'packed')";
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM allocations a " +
            "  JOIN order_items oi ON oi.id = a.order_item_id AND oi.tenant_id = a.tenant_id " +
            "  JOIN merchant_orders o ON o.id = oi.order_id AND o.tenant_id = a.tenant_id " +
            "  WHERE a.piece_id = ? AND a.tenant_id = ? AND a.status IN " + statuses +
            "    AND o.external_id LIKE 'internal:exchange:%' AND " + holdReplacementOrderSql("o") + ")",
            Boolean.class, pieceId, tenantId));
    }

    /** The request has a hold row neither fulfilled nor undone (Shopify still holds a unit Traced put there). */
    public static boolean hasOpenHold(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ? " +
            "  AND state IN " + OPEN_STATES_SQL + ")", Boolean.class, tenantId, requestId));
    }

    /**
     * R4 — the drawer's "Exchange item in Shopify" block for the request's latest cycle, or null when it has none.
     * {@code steps} in order, each present once it happened: put_aside, released, shipped, fulfilled_in_shopify, undone;
     * {@code action}: fulfil_in_shopify (fulfil_failed) | undo_in_shopify (undo_failed) | hold_in_shopify (hold_failed) —
     * absent when nothing is asked of a person. {@code trackingNumber} once shipped.
     */
    public static java.util.Map<String, Object> drawer(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        List<java.util.Map<String, Object>> rows = jdbc.queryForList(
            "SELECT state, held_at, fulfilled_at, undone_at, tracking_number FROM shopify_exchange_holds " +
            "WHERE tenant_id = ? AND request_id = ? AND cycle = (SELECT MAX(cycle) FROM shopify_exchange_holds " +
            "  WHERE tenant_id = ? AND request_id = ?) ORDER BY created_at, id",
            tenantId, requestId, tenantId, requestId);
        if (rows.isEmpty()) return null;
        boolean released = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM return_request_events WHERE tenant_id = ? AND request_id = ? " +
            "  AND event_type = 'shopify_exchange_released')", Boolean.class, tenantId, requestId));
        java.util.LinkedHashSet<String> steps = new java.util.LinkedHashSet<>();
        String action = null, tracking = null;
        for (java.util.Map<String, Object> r : rows) {
            String st = (String) r.get("state");
            if (r.get("held_at") != null) steps.add("put_aside");
            if (released && r.get("held_at") != null) steps.add("released");
            if ("fulfilled".equals(st)) {
                steps.add("shipped");
                if (r.get("tracking_number") != null) tracking = (String) r.get("tracking_number");
            }
            if ("fulfilled_in_shopify".equals(st)) steps.add("fulfilled_in_shopify");
            if ("undone".equals(st)) steps.add("undone");
            if ("fulfil_failed".equals(st)) action = "fulfil_in_shopify";
            else if ("undo_failed".equals(st) && action == null) action = "undo_in_shopify";
            else if ("hold_failed".equals(st) && action == null) action = "hold_in_shopify";
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("steps", List.copyOf(steps));
        if (action != null) out.put("action", action);
        // R4d — why the latest cycle isn't held any more while the request goes on: Traced released it (not approved
        // in time) — approving puts it aside again if in stock — or a fresh return is on its way (merge / added item /
        // approved after the release).
        java.util.Map<String, Object> rq = jdbc.queryForMap(
            "SELECT rr.status::text AS status, rr.shopify_hold_released_at AS released_at, " +
            "  EXISTS (SELECT 1 FROM return_request_events e WHERE e.tenant_id = rr.tenant_id AND e.request_id = rr.id " +
            "          AND e.event_type = 'shopify_exchange_rehold_wanted' AND e.occurred_at >= rr.shopify_hold_released_at) " +
            "    AS rehold, t.shopify_exchange_hold_release_days AS days " +
            "FROM return_requests rr JOIN tenants t ON t.id = rr.tenant_id WHERE rr.id = ? AND rr.tenant_id = ?",
            requestId, tenantId);
        if (rq.get("released_at") != null && List.of("requested", "approved", "pickup_booked", "received").contains(rq.get("status"))) {
            if (Boolean.TRUE.equals(rq.get("rehold"))) {
                out.put("note", "new_return_coming");
            } else if ("requested".equals(rq.get("status"))) {
                out.put("note", "released_not_approved");
                if (rq.get("days") != null) out.put("releaseDays", rq.get("days"));
            }
        }
        if (tracking != null) out.put("trackingNumber", tracking);
        List<java.util.Map<String, Object>> warnings = warnings(jdbc, tenantId, requestId);
        if (!warnings.isEmpty()) out.put("warnings", warnings);
        return out;
    }

    /**
     * R4e — what Shopify shows that Traced doesn't (dev store, R4 Step 0), each with the amount Shopify shows:
     * <ul>
     *   <li>{@code stale_balance} — the latest cycle was undone on a PAID order: Shopify keeps the cancelled exchange
     *       line's price as outstanding and no API call clears it (amount = the undone lines' price);</li>
     *   <li>{@code price_unmatched} — the replacement is cheaper than the price paid and Traced sent no discount (the
     *       difference is floored at 0): Shopify shows the difference as a refund owed, Traced owes nothing;</li>
     *   <li>{@code processed_no_refund} — the request was closed with no refund after its returned item was processed
     *       in Shopify: Shopify still shows the line's value as a refund owed.</li>
     * </ul>
     * Display only — nothing is sent to Shopify.
     */
    static List<java.util.Map<String, Object>> warnings(JdbcTemplate jdbc, UUID tenantId, UUID requestId) {
        List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        java.util.Map<String, Object> w = jdbc.queryForMap(
            "WITH latest AS (SELECT * FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ? " +
            "        AND cycle = (SELECT MAX(cycle) FROM shopify_exchange_holds WHERE tenant_id = ? AND request_id = ?)) " +
            "SELECT " +
            "  (SELECT SUM(l.expected_unit_price) FROM latest l WHERE l.state = 'undone') AS undone_price, " +
            "  (SELECT lower(COALESCE(o.raw->>'financial_status', o.raw->>'displayFinancialStatus')) " +
            "     FROM return_requests rr JOIN merchant_orders o ON o.id = rr.order_id AND o.tenant_id = rr.tenant_id " +
            "    WHERE rr.id = ? AND rr.tenant_id = ?) AS financial_status, " +
            "  (SELECT SUM(GREATEST(order_line_paid_unit_price(oi) - l.expected_unit_price, 0)) FROM latest l " +
            "     JOIN return_request_items i ON i.id = l.item_id AND i.tenant_id = l.tenant_id " +
            "     JOIN return_requests rr ON rr.id = i.request_id AND rr.tenant_id = i.tenant_id " +
            "     JOIN order_items oi ON oi.tenant_id = i.tenant_id AND oi.order_id = rr.order_id AND oi.id = COALESCE(i.order_item_id, " +
            "          (SELECT a.order_item_id FROM allocations a JOIN order_items x ON x.id = a.order_item_id " +
            "            WHERE a.piece_id = i.piece_id AND x.order_id = rr.order_id ORDER BY a.allocated_at DESC, a.id DESC LIMIT 1)) " +
            "    WHERE l.price_status = 'unmatched') AS unmatched_amount, " +
            "  EXISTS (SELECT 1 FROM latest l WHERE l.price_status = 'unmatched') AS unmatched, " +
            "  EXISTS (SELECT 1 FROM return_requests rr WHERE rr.id = ? AND rr.tenant_id = ? AND rr.status::text = 'closed' " +
            "          AND rr.close_reason = 'no_refund') " +
            "  AND EXISTS (SELECT 1 FROM shopify_return_actions a WHERE a.tenant_id = ? AND a.request_id = ? " +
            "          AND a.action = 'process' AND a.status = 'applied') AS processed_no_refund",
            tenantId, requestId, tenantId, requestId, requestId, tenantId, requestId, tenantId, tenantId, requestId);
        java.math.BigDecimal undone = (java.math.BigDecimal) w.get("undone_price");
        String fin = (String) w.get("financial_status");
        if (undone != null && undone.signum() > 0 && fin != null && java.util.Set.of("paid", "partially_paid",
                "partially_refunded").contains(fin)) {
            out.add(warning("stale_balance", undone));
        }
        java.math.BigDecimal unmatched = (java.math.BigDecimal) w.get("unmatched_amount");
        if (Boolean.TRUE.equals(w.get("unmatched")) && unmatched != null && unmatched.signum() > 0) {
            out.add(warning("price_unmatched", unmatched));
        }
        if (Boolean.TRUE.equals(w.get("processed_no_refund"))) out.add(warning("processed_no_refund", null));
        return out;
    }

    private static java.util.Map<String, Object> warning(String code, java.math.BigDecimal amount) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("code", code);
        if (amount != null) m.put("amount", amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        return m;
    }
}
