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
     * row not undone. Named by the request (G4b / Lookup, {@code replacement_order_id}) or by its exchanges row (Bosta).
     */
    public static String holdReplacementOrderSql(String o) {
        return "EXISTS (SELECT 1 FROM return_requests hrr " +
               "  JOIN shopify_exchange_holds hrh ON hrh.request_id = hrr.id AND hrh.tenant_id = hrr.tenant_id " +
               "  WHERE hrr.tenant_id = " + o + ".tenant_id AND hrr.type = 'exchange' AND hrh.state <> 'undone' " +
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
}
