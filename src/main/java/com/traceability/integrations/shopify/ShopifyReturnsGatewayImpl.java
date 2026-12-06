package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Real {@link ShopifyReturnsGateway} over {@link ShopifyGateway#executeGraphQLResponsePublic} (read only).
 * Every query was validated against the Admin GraphQL 2026-04 schema (2026-11-05). Scopes: Return, ExchangeLineItem,
 * ReverseFulfillmentOrder → read_returns; FulfillmentOrder at the merchant's own locations →
 * read_merchant_managed_fulfillment_orders. Return has no updatedAt / cancelledAt in 2026-04 (Traced stamps when it
 * first sees CANCELED); returnReason is deprecated — returnReasonDefinition.handle instead.
 */
@Service
class ShopifyReturnsGatewayImpl implements ShopifyReturnsGateway {

    private static final Logger log = LoggerFactory.getLogger(ShopifyReturnsGatewayImpl.class);

    static final int LINES_PAGE = 50;

    static final String RETURN_QUERY = """
            query TracedReturn($id: ID!) {
              return(id: $id) {
                id name status createdAt closedAt requestApprovedAt totalQuantity
                order { id }
                decline { reason note }
                returnLineItems(first: 50) {
                  pageInfo { hasNextPage }
                  nodes {
                    id quantity processedQuantity returnReasonNote customerNote
                    returnReasonDefinition { handle }
                    ... on ReturnLineItem { fulfillmentLineItem { id lineItem { id variant { id } } } }
                  }
                }
                exchangeLineItems(first: 50) {
                  pageInfo { hasNextPage }
                  nodes { id quantity processedQuantity variantId lineItems { id } }
                }
                reverseFulfillmentOrders(first: 10) {
                  nodes {
                    id status
                    lineItems(first: 50) {
                      nodes { id totalQuantity fulfillmentLineItem { id } dispositions { id type quantity location { id } } }
                    }
                  }
                }
              }
            }
            """;

    static final String ORDER_RETURNS_QUERY = """
            query TracedOrderReturns($ids: [ID!]!) {
              nodes(ids: $ids) { ... on Order { id returns(first: 10) { nodes { id } } } }
            }
            """;

    static final String FULFILLMENT_ORDER_QUERY = """
            query TracedFulfillmentOrder($id: ID!) {
              fulfillmentOrder(id: $id) {
                id status requestStatus createdAt updatedAt
                order { id }
                fulfillmentHolds { reason }
                lineItems(first: 50) {
                  pageInfo { hasNextPage }
                  nodes { id remainingQuantity totalQuantity lineItem { id variant { id } } }
                }
              }
            }
            """;

    static final String ORDER_FULFILLMENT_ORDERS_QUERY = """
            query TracedOrderFulfillmentOrders($id: ID!) {
              order(id: $id) { id fulfillmentOrders(first: 25) { nodes { id } } }
            }
            """;

    static final String RFO_ORDER_QUERY = """
            query TracedReverseFulfillmentOrder($id: ID!) {
              reverseFulfillmentOrder(id: $id) { id order { id } }
            }
            """;

    static final String RETURN_REASONS_QUERY = """
            query TracedReturnReasons($after: String) {
              returnReasonDefinitions(first: 250, after: $after, query: "deleted:false") {
                pageInfo { hasNextPage endCursor }
                nodes { id handle name deleted }
              }
            }
            """;

    /**
     * Catch-all reason, best first (bug 123ru7v47rc, 2026-12-06: marwan-nnrumxdy's "Other" has handle "other-reason",
     * so "unknown" was sent). Rank 0 = a perfect match (paging may stop there): handle "other" or "other-reason";
     * rank 1 = a handle starting with "other-" or a name equal to "Other" (any case); rank 2 = handle "unknown".
     */
    static final List<String> PERFECT_REASON_HANDLES = List.of("other", "other-reason");
    static final String LAST_RESORT_REASON_HANDLE = "unknown";

    /** The rank of a reason definition as the catch-all (lower is better), or -1 when it isn't one. */
    static int fallbackRank(String handle, String name) {
        String h = handle == null ? "" : handle;
        if (PERFECT_REASON_HANDLES.contains(h)) return 0;
        if (h.startsWith("other-") || (name != null && name.strip().equalsIgnoreCase("other"))) return 1;
        if (LAST_RESORT_REASON_HANDLE.equals(h)) return 2;
        return -1;
    }
    static final int REASON_PAGES = 4;
    static final Duration REASON_TTL = Duration.ofHours(24);
    static final Duration NO_REASON_TTL = Duration.ofHours(1);

    private record CachedReason(String id, Instant until) {}
    private final Map<String, CachedReason> reasonCache = new ConcurrentHashMap<>();

    private final ShopifyGateway shopify;
    private final ObjectMapper mapper;

    ShopifyReturnsGatewayImpl(ShopifyGateway shopify, ObjectMapper mapper) {
        this.shopify = shopify;
        this.mapper  = mapper;
    }

    @Override
    public JsonNode fetchReturn(String shopDomain, String token, String returnGid) {
        JsonNode node = data(shopDomain, token, RETURN_QUERY, vars("id", returnGid)).path("return");
        return node.isObject() ? node : null;
    }

    @Override
    public Map<String, List<String>> fetchOrderReturnIds(String shopDomain, String token, List<String> orderGids) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (orderGids.isEmpty()) return out;
        ObjectNode v = mapper.createObjectNode();
        ArrayNode ids = v.putArray("ids");
        orderGids.forEach(ids::add);
        for (JsonNode n : data(shopDomain, token, ORDER_RETURNS_QUERY, v).path("nodes")) {
            if (!n.isObject() || n.path("id").asText("").isEmpty()) continue;
            List<String> returns = new ArrayList<>();
            for (JsonNode r : n.path("returns").path("nodes")) returns.add(r.path("id").asText());
            out.put(n.path("id").asText(), returns);
        }
        return out;
    }

    @Override
    public JsonNode fetchFulfillmentOrder(String shopDomain, String token, String fulfillmentOrderGid) {
        JsonNode node = data(shopDomain, token, FULFILLMENT_ORDER_QUERY, vars("id", fulfillmentOrderGid))
            .path("fulfillmentOrder");
        return node.isObject() ? node : null;
    }

    @Override
    public List<String> fetchOrderFulfillmentOrderIds(String shopDomain, String token, String orderGid) {
        List<String> out = new ArrayList<>();
        JsonNode order = data(shopDomain, token, ORDER_FULFILLMENT_ORDERS_QUERY, vars("id", orderGid)).path("order");
        for (JsonNode fo : order.path("fulfillmentOrders").path("nodes")) out.add(fo.path("id").asText());
        return out;
    }

    @Override
    public String fetchReverseFulfillmentOrderOrderGid(String shopDomain, String token, String rfoGid) {
        JsonNode rfo = data(shopDomain, token, RFO_ORDER_QUERY, vars("id", rfoGid)).path("reverseFulfillmentOrder");
        String gid = rfo.path("order").path("id").asText("");
        return gid.isEmpty() ? null : gid;
    }

    @Override
    public String fetchFallbackReturnReasonId(String shopDomain, String token) {
        CachedReason c = reasonCache.get(shopDomain);
        if (c != null && Instant.now().isBefore(c.until())) return c.id();
        // The best candidate so far (lowest rank; on a tie, "other" before "other-reason", else the first seen).
        String handle = null, id = null;
        int best = Integer.MAX_VALUE;
        String after = null;
        int seen = 0;
        for (int page = 0; page < REASON_PAGES; page++) {
            ObjectNode v = mapper.createObjectNode();
            if (after == null) v.putNull("after"); else v.put("after", after);
            JsonNode conn = data(shopDomain, token, RETURN_REASONS_QUERY, v).path("returnReasonDefinitions");
            for (JsonNode n : conn.path("nodes")) {
                seen++;
                if (n.path("deleted").asBoolean(false)) continue;
                String h = n.path("handle").asText(""), nid = n.path("id").asText("");
                if (h.isEmpty() || nid.isEmpty()) continue;
                int rank = fallbackRank(h, n.path("name").asText(null));
                if (rank < 0) continue;
                boolean better = rank < best
                    || (rank == 0 && best == 0 && "other".equals(h) && !"other".equals(handle));
                if (better) { best = rank; handle = h; id = nid; }
            }
            // Stop early only on a perfect match; "unknown" or an "other-*" may still be beaten on a later page.
            if (best == 0) break;
            if (!conn.path("pageInfo").path("hasNextPage").asBoolean(false)) break;
            after = conn.path("pageInfo").path("endCursor").asText(null);
            if (after == null) break;
        }
        log.info("Shopify return reason fallback shop={} handle={} definitions_seen={}", shopDomain,
            handle == null ? "none" : handle, seen);
        reasonCache.put(shopDomain, new CachedReason(id, Instant.now().plus(id == null ? NO_REASON_TTL : REASON_TTL)));
        return id;
    }

    private ObjectNode vars(String k, String v) {
        return mapper.createObjectNode().put(k, v);
    }

    /** The data block; ACCESS_DENIED → {@link ShopifyReturnsAccessDeniedException}; any other error → ShopifyException. */
    private JsonNode data(String shopDomain, String token, String query, JsonNode variables) {
        JsonNode response = shopify.executeGraphQLResponsePublic(shopDomain, token, query, variables);
        if (response == null) throw new ShopifyException("Shopify GraphQL returned no response");
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            List<String> codes = ShopifyHttpGateway.graphQLErrorCodes(errors);
            if (codes.contains("ACCESS_DENIED")) {
                throw new ShopifyReturnsAccessDeniedException("Shopify ACCESS_DENIED for returns / fulfillment orders on "
                    + shopDomain);
            }
            throw new ShopifyException("Shopify GraphQL error " + codes + " on " + shopDomain);
        }
        JsonNode data = response.get("data");
        if (data == null || data.isNull()) throw new ShopifyException("Shopify GraphQL response has no data field");
        return data;
    }
}
