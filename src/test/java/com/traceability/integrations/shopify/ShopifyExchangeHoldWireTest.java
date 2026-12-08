package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R4 (approved 2026-12-08) — every exchange-hold mutation on the wire, one attempt each, and its classification:
 * <ul>
 *   <li>w1 returnCreate WITH the exchange line: variant, quantity, appliedDiscount (amount + currency) — never a fee,
 *       never a notification; the returned line as S5b</li>
 *   <li>w2 no discount (matched at the variant's price, or unmatched) → no appliedDiscount key at all</li>
 *   <li>w3 returnProcess of the exchange lines only (no returned line), notifyCustomer false</li>
 *   <li>w4 fulfillmentOrderMove: the FO and the location passed (the Traced Main location — chosen by the caller)</li>
 *   <li>w5 fulfillmentOrderHold: reason OTHER, handle traced-exchange, notifyMerchant false</li>
 *   <li>w6 fulfillmentOrderReleaseHold names exactly the holds given</li>
 *   <li>w7 fulfillmentCreate: the whole FO, the tracking number + company, notifyCustomer false</li>
 *   <li>w8 the undo: refundCreate @idempotent, refundLineItems restockType CANCEL at the FO's location, NO transaction,
 *       no refund method, notify false</li>
 *   <li>c1 classification: 5xx → AMBIGUOUS (never re-sent), userErrors → DEFINITE, ok → OK; one HTTP call each</li>
 *   <li>p1 prices: a LineItem's discounted unit price and a variant's price, by id</li>
 * </ul>
 */
class ShopifyExchangeHoldWireTest {

    private static final ObjectMapper M = new ObjectMapper();
    private final List<JsonNode> bodies = new ArrayList<>();
    private String answer = "{\"data\":{\"x\":{\"userErrors\":[]}}}";
    private HttpStatus status = HttpStatus.OK;

    private ShopifyExchangeHoldGatewayImpl gateway() {
        ClientHttpRequestInterceptor i = (request, body, execution) -> {
            bodies.add(M.readTree(new String(body, StandardCharsets.UTF_8)));
            MockClientHttpResponse resp = new MockClientHttpResponse(answer.getBytes(StandardCharsets.UTF_8), status);
            resp.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return resp;
        };
        ShopifyHttpGateway http = new ShopifyHttpGateway(RestClient.builder().requestInterceptor(i), M, "2026-04", "id", "secret");
        return new ShopifyExchangeHoldGatewayImpl(http, M);
    }

    private void ok(String field, String payload) {
        answer = "{\"data\":{\"" + field + "\":" + payload + "}}";
    }

    @Test
    void w1_returnCreate_withExchangeLine_discountOnly() {
        ok("returnCreate", "{\"return\":{\"id\":\"gid://shopify/Return/1\",\"name\":\"#1-R1\",\"status\":\"OPEN\"," +
            "\"exchangeLineItems\":{\"nodes\":[{\"id\":\"gid://shopify/ExchangeLineItem/9\",\"quantity\":1," +
            "\"variant\":{\"id\":\"gid://shopify/ProductVariant/5\"}}]}},\"userErrors\":[]}");
        ReturnsWriteResponse r = gateway().returnCreateWithExchange("s.myshopify.com", "t", "gid://shopify/Order/1",
            Instant.parse("2026-12-08T10:00:00Z"),
            List.of(new ShopifyReturnsWriteGateway.CreateLine("gid://shopify/FulfillmentLineItem/7", 1, "Traced RR-ABCDEF · x")),
            List.of(new ShopifyExchangeHoldGateway.ExchangeLineIn("gid://shopify/ProductVariant/5", 1,
                new BigDecimal("120"), "Traced RR-ABCDEF exchange price", "EGP")));
        assertThat(r.ok()).isTrue();
        assertThat(bodies).hasSize(1);
        JsonNode input = bodies.get(0).path("variables").path("returnInput");
        assertThat(input.path("returnLineItems")).hasSize(1);
        JsonNode x = input.path("exchangeLineItems").get(0);
        assertThat(x.path("variantId").asText()).isEqualTo("gid://shopify/ProductVariant/5");
        assertThat(x.path("quantity").asInt()).isEqualTo(1);
        assertThat(x.path("appliedDiscount").path("value").path("amount").path("amount").asText()).isEqualTo("120.00");
        assertThat(x.path("appliedDiscount").path("value").path("amount").path("currencyCode").asText()).isEqualTo("EGP");
        for (String banned : List.of("returnShippingFee", "restockingFee", "notifyCustomer")) {
            assertThat(input.has(banned)).as(banned).isFalse();
            assertThat(x.has(banned)).as(banned).isFalse();
        }
    }

    @Test
    void w2_noDiscount_noAppliedDiscountKey() {
        ok("returnCreate", "{\"return\":{\"id\":\"gid://shopify/Return/1\"},\"userErrors\":[]}");
        gateway().returnCreateWithExchange("s.myshopify.com", "t", "gid://shopify/Order/1", null,
            List.of(new ShopifyReturnsWriteGateway.CreateLine("gid://shopify/FulfillmentLineItem/7", 1, "n")),
            List.of(new ShopifyExchangeHoldGateway.ExchangeLineIn("gid://shopify/ProductVariant/5", 1, null, null, "EGP")));
        JsonNode x = bodies.get(0).path("variables").path("returnInput").path("exchangeLineItems").get(0);
        assertThat(x.has("appliedDiscount")).isFalse();
    }

    @Test
    void w3_returnProcess_exchangeLinesOnly() {
        ok("returnProcess", "{\"return\":{\"id\":\"gid://shopify/Return/1\",\"status\":\"OPEN\"},\"userErrors\":[]}");
        Map<String, Integer> lines = new LinkedHashMap<>();
        lines.put("gid://shopify/ExchangeLineItem/9", 1);
        gateway().returnProcessExchange("s.myshopify.com", "t", "gid://shopify/Return/1", lines);
        JsonNode input = bodies.get(0).path("variables").path("input");
        assertThat(input.path("returnLineItems")).isEmpty();
        assertThat(input.path("exchangeLineItems").get(0).path("id").asText()).isEqualTo("gid://shopify/ExchangeLineItem/9");
        assertThat(input.path("notifyCustomer").asBoolean(true)).isFalse();
        assertThat(input.has("financialTransfer")).isFalse();
    }

    @Test
    void w4_move_toTheGivenLocation() {
        ok("fulfillmentOrderMove", "{\"movedFulfillmentOrder\":{\"id\":\"gid://shopify/FulfillmentOrder/2\"},\"userErrors\":[]}");
        ReturnsWriteResponse r = gateway().fulfillmentOrderMove("s.myshopify.com", "t", "gid://shopify/FulfillmentOrder/1",
            "gid://shopify/Location/77");
        assertThat(r.ok()).isTrue();
        JsonNode v = bodies.get(0).path("variables");
        assertThat(v.path("id").asText()).isEqualTo("gid://shopify/FulfillmentOrder/1");
        assertThat(v.path("newLocationId").asText()).isEqualTo("gid://shopify/Location/77");
    }

    @Test
    void w5_hold_ours() {
        ok("fulfillmentOrderHold", "{\"fulfillmentHold\":{\"id\":\"gid://shopify/FulfillmentHold/3\",\"handle\":\"traced-exchange\"},\"userErrors\":[]}");
        gateway().fulfillmentOrderHold("s.myshopify.com", "t", "gid://shopify/FulfillmentOrder/1", "Traced RR-ABCDEF");
        JsonNode h = bodies.get(0).path("variables").path("fulfillmentHold");
        assertThat(h.path("reason").asText()).isEqualTo("OTHER");
        assertThat(h.path("handle").asText()).isEqualTo("traced-exchange");
        assertThat(h.path("notifyMerchant").asBoolean(true)).isFalse();
    }

    @Test
    void w6_release_exactlyTheGivenHolds() {
        ok("fulfillmentOrderReleaseHold", "{\"fulfillmentOrder\":{\"id\":\"gid://shopify/FulfillmentOrder/1\"},\"userErrors\":[]}");
        gateway().fulfillmentOrderReleaseHold("s.myshopify.com", "t", "gid://shopify/FulfillmentOrder/1",
            List.of("gid://shopify/FulfillmentHold/3", "gid://shopify/FulfillmentHold/4"));
        JsonNode ids = bodies.get(0).path("variables").path("holdIds");
        assertThat(ids).hasSize(2);
        assertThat(ids.get(0).asText()).isEqualTo("gid://shopify/FulfillmentHold/3");
    }

    @Test
    void w7_fulfil_withTracking_noNotification() {
        ok("fulfillmentCreate", "{\"fulfillment\":{\"id\":\"gid://shopify/Fulfillment/8\",\"status\":\"SUCCESS\"},\"userErrors\":[]}");
        gateway().fulfillmentCreate("s.myshopify.com", "t", "gid://shopify/FulfillmentOrder/1", "Bosta", "4450409391");
        JsonNode f = bodies.get(0).path("variables").path("fulfillment");
        assertThat(f.path("notifyCustomer").asBoolean(true)).isFalse();
        assertThat(f.path("lineItemsByFulfillmentOrder").get(0).path("fulfillmentOrderId").asText())
            .isEqualTo("gid://shopify/FulfillmentOrder/1");
        assertThat(f.path("trackingInfo").path("number").asText()).isEqualTo("4450409391");
        assertThat(f.path("trackingInfo").path("company").asText()).isEqualTo("Bosta");
    }

    @Test
    void w8_undo_cancelRestock_noMoney() {
        ok("refundCreate", "{\"refund\":{\"id\":\"gid://shopify/Refund/6\"},\"userErrors\":[]}");
        gateway().exchangeLineCancel("s.myshopify.com", "t", "gid://shopify/Order/1", "gid://shopify/LineItem/11", 1,
            "gid://shopify/Location/77", "Traced RR-ABCDEF · released", "traced-exchange-undo-x");
        JsonNode body = bodies.get(0);
        assertThat(body.path("query").asText()).contains("@idempotent(key: $key)");
        JsonNode v = body.path("variables");
        assertThat(v.path("key").asText()).isEqualTo("traced-exchange-undo-x");
        JsonNode input = v.path("input");
        assertThat(input.path("transactions")).isEmpty();
        assertThat(input.has("refundMethods")).isFalse();
        assertThat(input.has("shipping")).isFalse();
        assertThat(input.path("notify").asBoolean(true)).isFalse();
        JsonNode line = input.path("refundLineItems").get(0);
        assertThat(line.path("restockType").asText()).isEqualTo("CANCEL");
        assertThat(line.path("locationId").asText()).isEqualTo("gid://shopify/Location/77");
        assertThat(line.path("lineItemId").asText()).isEqualTo("gid://shopify/LineItem/11");
    }

    @Test
    void c1_classification_oneCallEach() {
        status = HttpStatus.BAD_GATEWAY;
        answer = "{}";
        ReturnsWriteResponse amb = gateway().fulfillmentCreate("s.myshopify.com", "t", "gid://shopify/FulfillmentOrder/1",
            "Bosta", "1");
        assertThat(amb.ambiguous()).isTrue();
        assertThat(bodies).hasSize(1);

        status = HttpStatus.OK;
        ok("fulfillmentOrderHold", "{\"fulfillmentHold\":null,\"userErrors\":[{\"field\":[\"id\"],\"message\":\"m\"}]}");
        ReturnsWriteResponse def = gateway().fulfillmentOrderHold("s.myshopify.com", "t", "gid://shopify/FulfillmentOrder/1", null);
        assertThat(def.definite()).isTrue();
        assertThat(bodies).hasSize(2);
    }

    @Test
    void p1_prices_lineItemAndVariant() {
        answer = "{\"data\":{\"nodes\":[{\"id\":\"gid://shopify/LineItem/11\",\"discountedUnitPriceAfterAllDiscountsSet\":" +
            "{\"shopMoney\":{\"amount\":\"450.0\"}}},{\"id\":\"gid://shopify/ProductVariant/5\",\"price\":\"500.00\"},null]}}";
        Map<String, BigDecimal> p = gateway().prices("s.myshopify.com", "t",
            List.of("gid://shopify/LineItem/11", "gid://shopify/ProductVariant/5", "gid://shopify/ProductVariant/6"));
        assertThat(p.get("gid://shopify/LineItem/11")).isEqualByComparingTo("450");
        assertThat(p.get("gid://shopify/ProductVariant/5")).isEqualByComparingTo("500");
        assertThat(p).doesNotContainKey("gid://shopify/ProductVariant/6");
    }
}
