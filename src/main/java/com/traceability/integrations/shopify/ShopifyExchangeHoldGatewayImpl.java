package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Real {@link ShopifyExchangeHoldGateway} (R4). Reads through the normal transport; every write through
 * {@link ShopifyGateway#executeReturnsWriteOnce} (one attempt, classified OK / DEFINITE / ACCESS_DENIED / AMBIGUOUS).
 * Responses are logged as a SHAPE only, like the S5a gateway (never an id, name, note or message we sent).
 * <p>Every document here is validated against the Admin API 2026-04 schema by ShopifyR4GraphQLSchemaTest (2026-12-11:
 * {@code ExchangeLineItem} has a scalar {@code variantId}, not a {@code variant} object — selecting
 * {@code variant { id }} made Shopify refuse the whole returnCreate with {@code undefinedField}).
 */
@Service
class ShopifyExchangeHoldGatewayImpl implements ShopifyExchangeHoldGateway {

    private static final Logger log = LoggerFactory.getLogger(ShopifyExchangeHoldGatewayImpl.class);

    static final String RETURN_CREATE_EXCHANGE = """
            mutation TracedReturnCreateExchange($returnInput: ReturnInput!) {
              returnCreate(returnInput: $returnInput) {
                return { id name status exchangeLineItems(first: 20) { nodes { id quantity variantId } } }
                userErrors { field message code }
              }
            }
            """;

    static final String RETURN_PROCESS_EXCHANGE = """
            mutation TracedReturnProcessExchange($input: ReturnProcessInput!) {
              returnProcess(input: $input) {
                return { id status }
                userErrors { field message code }
              }
            }
            """;

    static final String EXCHANGE_STATE_QUERY = """
            query TracedExchangeState($id: ID!) {
              return(id: $id) {
                id name status
                exchangeLineItems(first: 20) {
                  nodes {
                    id quantity processedQuantity
                    variantId
                    lineItems { id currentQuantity discountedUnitPriceAfterAllDiscountsSet { shopMoney { amount } } }
                  }
                }
                order {
                  id
                  fulfillmentOrders(first: 30) {
                    nodes {
                      id status
                      assignedLocation { location { id } }
                      fulfillmentHolds { id handle reason }
                      lineItems(first: 50) { nodes { id remainingQuantity lineItem { id } } }
                    }
                  }
                }
              }
            }
            """;

    static final String PRICES_QUERY = """
            query TracedExchangePrices($ids: [ID!]!) {
              nodes(ids: $ids) {
                ... on LineItem { id discountedUnitPriceAfterAllDiscountsSet { shopMoney { amount } } }
                ... on ProductVariant { id price }
              }
            }
            """;

    static final String FO_MOVE = """
            mutation TracedFulfillmentOrderMove($id: ID!, $newLocationId: ID!) {
              fulfillmentOrderMove(id: $id, newLocationId: $newLocationId) {
                movedFulfillmentOrder { id status assignedLocation { location { id } } }
                originalFulfillmentOrder { id status }
                userErrors { field message }
              }
            }
            """;

    static final String FO_HOLD = """
            mutation TracedFulfillmentOrderHold($id: ID!, $fulfillmentHold: FulfillmentOrderHoldInput!) {
              fulfillmentOrderHold(id: $id, fulfillmentHold: $fulfillmentHold) {
                fulfillmentHold { id handle }
                fulfillmentOrder { id status }
                userErrors { field message }
              }
            }
            """;

    static final String FO_RELEASE_HOLD = """
            mutation TracedFulfillmentOrderReleaseHold($id: ID!, $holdIds: [ID!]) {
              fulfillmentOrderReleaseHold(id: $id, holdIds: $holdIds) {
                fulfillmentOrder { id status }
                userErrors { field message }
              }
            }
            """;

    static final String FULFILLMENT_CREATE = """
            mutation TracedFulfillmentCreate($fulfillment: FulfillmentInput!) {
              fulfillmentCreate(fulfillment: $fulfillment) {
                fulfillment { id status }
                userErrors { field message }
              }
            }
            """;

    /** R4: the exchange line's units CANCELLED — no transaction, no refund method (ShopifyExchangeHoldGuardTest). */
    static final String EXCHANGE_LINE_CANCEL = """
            mutation TracedExchangeLineCancel($input: RefundInput!, $key: String!) {
              refundCreate(input: $input) @idempotent(key: $key) {
                refund { id }
                userErrors { field message }
              }
            }
            """;

    /** The ONE restock type this gateway sends. */
    static final String RESTOCK_TYPE = "CANCEL";

    private final ShopifyGateway shopify;
    private final ObjectMapper mapper;

    ShopifyExchangeHoldGatewayImpl(ShopifyGateway shopify, ObjectMapper mapper) {
        this.shopify = shopify;
        this.mapper = mapper;
    }

    // ── reads ───────────────────────────────────────────────────────────────────────────────────

    @Override
    public JsonNode exchangeState(String shopDomain, String token, String returnGid) {
        return read(shopDomain, token, EXCHANGE_STATE_QUERY, mapper.createObjectNode().put("id", returnGid), "return")
            .path("return");
    }

    @Override
    public Map<String, BigDecimal> prices(String shopDomain, String token, List<String> ids) {
        ObjectNode vars = mapper.createObjectNode();
        ArrayNode a = vars.putArray("ids");
        ids.forEach(a::add);
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        for (JsonNode n : read(shopDomain, token, PRICES_QUERY, vars, "nodes").path("nodes")) {
            if (n == null || n.isNull()) continue;
            String id = n.path("id").asText("");
            String amount = n.has("price") ? n.path("price").asText(null)
                : n.path("discountedUnitPriceAfterAllDiscountsSet").path("shopMoney").path("amount").asText(null);
            if (id.isEmpty() || amount == null) continue;
            try {
                out.put(id, new BigDecimal(amount));
            } catch (NumberFormatException ignored) {
                // an unreadable price is left out — the caller treats it as unknown
            }
        }
        return out;
    }

    private JsonNode read(String shopDomain, String token, String query, JsonNode vars, String what) {
        JsonNode response = shopify.executeGraphQLResponsePublic(shopDomain, token, query, vars);
        log.info("Shopify exchange read {} shop={} shape={}", what, shopDomain, ShopifyReturnsWriteGatewayImpl.shape(response));
        if (response == null) throw new ShopifyException("Shopify GraphQL returned no response");
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            List<String> codes = ShopifyHttpGateway.graphQLErrorCodes(errors);
            if (codes.contains("ACCESS_DENIED")) {
                throw new ShopifyReturnsAccessDeniedException("Shopify ACCESS_DENIED for " + what + " on " + shopDomain);
            }
            throw new ShopifyException("Shopify GraphQL error " + codes + " on " + shopDomain);
        }
        JsonNode data = response.get("data");
        if (data == null || data.isNull()) throw new ShopifyException("Shopify GraphQL response has no data field");
        return data;
    }

    // ── writes ──────────────────────────────────────────────────────────────────────────────────

    @Override
    public ReturnsWriteResponse returnCreateWithExchange(String shopDomain, String token, String orderGid,
                                                         Instant requestedAt,
                                                         List<ShopifyReturnsWriteGateway.CreateLine> returnLines,
                                                         List<ExchangeLineIn> exchangeLines) {
        if (returnLines == null || returnLines.isEmpty()) throw new IllegalArgumentException("needs a returned line");
        if (exchangeLines == null || exchangeLines.isEmpty()) throw new IllegalArgumentException("needs an exchange line");
        ObjectNode input = mapper.createObjectNode().put("orderId", orderGid);
        if (requestedAt != null) input.put("requestedAt", requestedAt.toString());
        ArrayNode rl = input.putArray("returnLineItems");
        for (ShopifyReturnsWriteGateway.CreateLine l : returnLines) {
            if (l.quantity() <= 0) throw new IllegalArgumentException("returnCreate needs a positive quantity");
            ObjectNode n = rl.addObject().put("fulfillmentLineItemId", l.fulfillmentLineItemGid()).put("quantity", l.quantity());
            if (l.note() != null) n.put("returnReasonNote", ShopifyReturnsWriteGatewayImpl.noteWithinLimit(l.note()));
            if (l.returnReasonDefinitionGid() != null) n.put("returnReasonDefinitionId", l.returnReasonDefinitionGid());
        }
        ArrayNode xl = input.putArray("exchangeLineItems");
        for (ExchangeLineIn x : exchangeLines) {
            if (x.quantity() <= 0) throw new IllegalArgumentException("an exchange line needs a positive quantity");
            ObjectNode n = xl.addObject().put("variantId", x.variantGid()).put("quantity", x.quantity());
            if (x.discount() != null && x.discount().signum() > 0) {
                if (x.currencyCode() == null) throw new IllegalArgumentException("a discount needs its currency");
                ObjectNode d = n.putObject("appliedDiscount");
                if (x.discountNote() != null) d.put("description", ShopifyReturnsWriteGatewayImpl.noteWithinLimit(x.discountNote()));
                d.putObject("value").putObject("amount")
                    .put("amount", x.discount().setScale(2, RoundingMode.HALF_UP).toPlainString())
                    .put("currencyCode", x.currencyCode());
            }
        }
        ObjectNode vars = mapper.createObjectNode();
        vars.set("returnInput", input);
        return write(shopDomain, token, RETURN_CREATE_EXCHANGE, vars, "returnCreate");
    }

    @Override
    public ReturnsWriteResponse returnProcessExchange(String shopDomain, String token, String returnGid,
                                                      Map<String, Integer> exchangeLines) {
        if (exchangeLines == null || exchangeLines.isEmpty()) throw new IllegalArgumentException("needs an exchange line");
        ObjectNode input = mapper.createObjectNode().put("returnId", returnGid).put("notifyCustomer", false);
        input.putArray("returnLineItems");
        ArrayNode xl = input.putArray("exchangeLineItems");
        for (Map.Entry<String, Integer> e : exchangeLines.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) throw new IllegalArgumentException("needs a positive quantity");
            xl.addObject().put("id", e.getKey()).put("quantity", e.getValue());
        }
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        return write(shopDomain, token, RETURN_PROCESS_EXCHANGE, vars, "returnProcess");
    }

    @Override
    public ReturnsWriteResponse fulfillmentOrderMove(String shopDomain, String token, String foGid, String locationGid) {
        if (foGid == null || locationGid == null) throw new IllegalArgumentException("needs a fulfillment order and a location");
        return write(shopDomain, token, FO_MOVE,
            mapper.createObjectNode().put("id", foGid).put("newLocationId", locationGid), "fulfillmentOrderMove");
    }

    @Override
    public ReturnsWriteResponse fulfillmentOrderHold(String shopDomain, String token, String foGid, String reasonNotes) {
        ObjectNode vars = mapper.createObjectNode().put("id", foGid);
        ObjectNode hold = vars.putObject("fulfillmentHold")
            .put("reason", "OTHER")
            .put("handle", HOLD_HANDLE)
            .put("notifyMerchant", false);
        if (reasonNotes != null) hold.put("reasonNotes", ShopifyReturnsWriteGatewayImpl.noteWithinLimit(reasonNotes));
        return write(shopDomain, token, FO_HOLD, vars, "fulfillmentOrderHold");
    }

    @Override
    public ReturnsWriteResponse fulfillmentOrderReleaseHold(String shopDomain, String token, String foGid,
                                                            List<String> holdIds) {
        if (holdIds == null || holdIds.isEmpty()) throw new IllegalArgumentException("names the holds it releases");
        ObjectNode vars = mapper.createObjectNode().put("id", foGid);
        ArrayNode ids = vars.putArray("holdIds");
        holdIds.forEach(ids::add);
        return write(shopDomain, token, FO_RELEASE_HOLD, vars, "fulfillmentOrderReleaseHold");
    }

    @Override
    public ReturnsWriteResponse fulfillmentCreate(String shopDomain, String token, String foGid, String company,
                                                  String number) {
        if (number == null || number.isBlank()) throw new IllegalArgumentException("fulfillmentCreate needs a tracking number");
        ObjectNode f = mapper.createObjectNode().put("notifyCustomer", false);
        f.putArray("lineItemsByFulfillmentOrder").addObject().put("fulfillmentOrderId", foGid);
        ObjectNode t = f.putObject("trackingInfo").put("number", number);
        if (company != null) t.put("company", company);
        ObjectNode vars = mapper.createObjectNode();
        vars.set("fulfillment", f);
        return write(shopDomain, token, FULFILLMENT_CREATE, vars, "fulfillmentCreate");
    }

    @Override
    public ReturnsWriteResponse exchangeLineCancel(String shopDomain, String token, String orderGid, String lineItemGid,
                                                   int quantity, String locationGid, String note, String idempotencyKey) {
        if (quantity <= 0) throw new IllegalArgumentException("needs a positive quantity");
        if (idempotencyKey == null || idempotencyKey.isBlank()) throw new IllegalArgumentException("needs a key");
        ObjectNode input = mapper.createObjectNode().put("orderId", orderGid).put("notify", false);
        if (note != null) input.put("note", note);
        ObjectNode line = input.putArray("refundLineItems").addObject()
            .put("lineItemId", lineItemGid).put("quantity", quantity).put("restockType", RESTOCK_TYPE);
        if (locationGid != null) line.put("locationId", locationGid);
        input.putArray("transactions");
        ObjectNode vars = mapper.createObjectNode().put("key", idempotencyKey);
        vars.set("input", input);
        return write(shopDomain, token, EXCHANGE_LINE_CANCEL, vars, "refundCreate");
    }

    private ReturnsWriteResponse write(String shopDomain, String token, String mutation, JsonNode vars, String field) {
        ReturnsWriteResponse r = shopify.executeReturnsWriteOnce(shopDomain, token, mutation, vars, field);
        log.info("Shopify exchange write {} shop={} outcome={} reason={} shape={}", field, shopDomain, r.kind(),
            r.reason(), ShopifyReturnsWriteGatewayImpl.shape(r.response()));
        for (String e : ShopifyReturnsWriteGatewayImpl.userErrorDetails(r.response(), field)) {
            log.warn("Shopify exchange write {} shop={} userError {}", field, shopDomain, e);
        }
        return r;
    }
}
