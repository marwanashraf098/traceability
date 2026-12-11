package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R4 fix 1 (2026-12-11) — every GraphQL document the returns / exchange-hold gateways send, validated against the Admin
 * API 2026-04 schema (the version {@code shopify.api-version} pins; fixture made by scripts/dev/trim_shopify_schema.mjs).
 * The R4 live check failed because {@code returnCreate}'s selection asked for {@code ExchangeLineItem.variant { id }} —
 * 2026-04 has a scalar {@code variantId} — and Shopify refused the whole document ({@code undefinedField}); the wire
 * tests' fake responses echoed the same wrong shape, so nothing caught it.
 * <ul>
 *   <li>s1 every document constant of ShopifyExchangeHoldGatewayImpl, ShopifyReturnsWriteGatewayImpl and
 *       ShopifyReturnsGatewayImpl is valid (a new constant is covered by construction)</li>
 *   <li>s2 every R4 gateway call — the document AND the variables it actually sends (input fields, required fields,
 *       enum values), including the appliedDiscount input</li>
 *   <li>s3 the validator catches the 2026-12-11 bug (variant { id } on ExchangeLineItem → undefinedField) and a wrong
 *       input field — it isn't vacuous</li>
 *   <li>c1 a validation-only answer (no data, every error a validation code) is DEFINITE — nothing ran, safe to send
 *       again; c2 an unknown / mixed code or any data stays AMBIGUOUS</li>
 * </ul>
 */
class ShopifyR4GraphQLSchemaTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final ShopifyAdminSchema SCHEMA = ShopifyAdminSchema.load("2026-04");

    private final List<JsonNode> bodies = new ArrayList<>();
    private String answer = "{\"data\":{\"x\":{\"userErrors\":[]}}}";

    private ShopifyHttpGateway http() {
        ClientHttpRequestInterceptor i = (request, body, execution) -> {
            bodies.add(M.readTree(new String(body, StandardCharsets.UTF_8)));
            MockClientHttpResponse resp = new MockClientHttpResponse(answer.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            resp.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return resp;
        };
        return new ShopifyHttpGateway(RestClient.builder().requestInterceptor(i), M, "2026-04", "id", "secret");
    }

    static Map<String, String> documents(Class<?> c) throws IllegalAccessException {
        Map<String, String> out = new LinkedHashMap<>();
        for (Field f : c.getDeclaredFields()) {
            if (f.getType() != String.class || !Modifier.isStatic(f.getModifiers()) || !Modifier.isFinal(f.getModifiers())) continue;
            f.setAccessible(true);
            String v = ((String) f.get(null)).strip();
            if (v.startsWith("query") || v.startsWith("mutation") || v.startsWith("{")) out.put(c.getSimpleName() + "." + f.getName(), v);
        }
        return out;
    }

    @Test
    void s1_everyDocumentConstant_isValidAgainst2026_04() throws Exception {
        Map<String, String> docs = new LinkedHashMap<>();
        docs.putAll(documents(ShopifyExchangeHoldGatewayImpl.class));
        docs.putAll(documents(ShopifyReturnsWriteGatewayImpl.class));
        docs.putAll(documents(ShopifyReturnsGatewayImpl.class));
        assertThat(docs).as("documents found").hasSizeGreaterThanOrEqualTo(20);
        Map<String, List<String>> problems = new LinkedHashMap<>();
        docs.forEach((name, doc) -> {
            List<String> e = SCHEMA.validate(doc, null);
            if (!e.isEmpty()) problems.put(name, e);
        });
        assertThat(problems).isEmpty();
    }

    @Test
    void s2_everyR4Call_documentAndVariables_valid() {
        ShopifyExchangeHoldGatewayImpl g = new ShopifyExchangeHoldGatewayImpl(http(), M);
        String shop = "s.myshopify.com";
        g.returnCreateWithExchange(shop, "t", "gid://shopify/Order/1", Instant.parse("2026-12-08T10:00:00Z"),
            List.of(new ShopifyReturnsWriteGateway.CreateLine("gid://shopify/FulfillmentLineItem/7", 1,
                "Traced RR-ABCDEF · x", "gid://shopify/ReturnReasonDefinition/3")),
            List.of(new ShopifyExchangeHoldGateway.ExchangeLineIn("gid://shopify/ProductVariant/5", 1,
                    new BigDecimal("120"), "Traced RR-ABCDEF exchange price", "EGP"),
                new ShopifyExchangeHoldGateway.ExchangeLineIn("gid://shopify/ProductVariant/6", 1, null, null, null)));
        g.returnProcessExchange(shop, "t", "gid://shopify/Return/1", Map.of("gid://shopify/ExchangeLineItem/9", 1));
        g.fulfillmentOrderMove(shop, "t", "gid://shopify/FulfillmentOrder/2", "gid://shopify/Location/3");
        g.fulfillmentOrderHold(shop, "t", "gid://shopify/FulfillmentOrder/2", "Traced RR-ABCDEF exchange");
        g.fulfillmentOrderHold(shop, "t", "gid://shopify/FulfillmentOrder/2", null);
        g.fulfillmentOrderReleaseHold(shop, "t", "gid://shopify/FulfillmentOrder/2", List.of("gid://shopify/FulfillmentHold/4"));
        g.fulfillmentCreate(shop, "t", "gid://shopify/FulfillmentOrder/2", "Bosta", "123456789");
        g.fulfillmentCreate(shop, "t", "gid://shopify/FulfillmentOrder/2", null, "123456789");
        g.exchangeLineCancel(shop, "t", "gid://shopify/Order/1", "gid://shopify/LineItem/8", 1,
            "gid://shopify/Location/3", "Traced RR-ABCDEF", "key-1");
        g.exchangeLineCancel(shop, "t", "gid://shopify/Order/1", "gid://shopify/LineItem/8", 1, null, null, "key-2");
        answer = "{\"data\":{\"return\":null,\"nodes\":[]}}";
        g.exchangeState(shop, "t", "gid://shopify/Return/1");
        g.prices(shop, "t", List.of("gid://shopify/ProductVariant/5", "gid://shopify/LineItem/8"));

        assertThat(bodies).hasSize(12);
        Map<Integer, List<String>> problems = new LinkedHashMap<>();
        for (int i = 0; i < bodies.size(); i++) {
            List<String> e = SCHEMA.validate(bodies.get(i).path("query").asText(), bodies.get(i).path("variables"));
            if (!e.isEmpty()) problems.put(i, e);
        }
        assertThat(problems).isEmpty();
    }

    @Test
    void s3_validatorCatchesTheBug_andABadInputField() {
        String bug = """
            mutation X($returnInput: ReturnInput!) {
              returnCreate(returnInput: $returnInput) {
                return { id exchangeLineItems(first: 20) { nodes { id quantity variant { id } } } }
                userErrors { field message code }
              }
            }
            """;
        assertThat(SCHEMA.validate(bug, null)).anySatisfy(e -> assertThat(e).contains("undefinedField variant on ExchangeLineItem"));
        assertThat(SCHEMA.validate(bug.replace("variant { id }", "variantId"), null)).isEmpty();

        JsonNode badVars = M.createObjectNode().set("returnInput", M.createObjectNode().put("orderId", "gid://shopify/Order/1")
            .set("exchangeLineItems", M.createArrayNode().add(M.createObjectNode().put("variantId", "v").put("quantity", 1)
                .set("appliedDiscount", M.createObjectNode().set("value", M.createObjectNode().put("fixedAmount", "1"))))));
        assertThat(SCHEMA.validate(bug.replace("variant { id }", "variantId"), badVars))
            .anySatisfy(e -> assertThat(e).contains("has no field fixedAmount"));
    }

    @Test
    void s4_theLiveDocuments_fromBeforeTheFix_wouldFail() {
        String before = ShopifyExchangeHoldGatewayImpl.EXCHANGE_STATE_QUERY.replace("variantId", "variant { id }");
        assertThat(SCHEMA.validate(before, null)).isNotEmpty();
    }

    // ── classification of a validation-only answer ──────────────────────────────────────────────

    private ReturnsWriteResponse create(String response) {
        answer = response;
        bodies.clear();
        ReturnsWriteResponse r = new ShopifyExchangeHoldGatewayImpl(http(), M).returnCreateWithExchange("s.myshopify.com", "t",
            "gid://shopify/Order/1", null,
            List.of(new ShopifyReturnsWriteGateway.CreateLine("gid://shopify/FulfillmentLineItem/7", 1, "n")),
            List.of(new ShopifyExchangeHoldGateway.ExchangeLineIn("gid://shopify/ProductVariant/5", 1, null, null, null)));
        assertThat(bodies).as("one attempt").hasSize(1);
        return r;
    }

    @Test
    void c1_validationOnly_noData_isDefinite() {
        ReturnsWriteResponse r = create("{\"errors\":[{\"message\":\"Field 'variant' doesn't exist on type 'ExchangeLineItem'\"," +
            "\"locations\":[{\"line\":3,\"column\":60}],\"path\":[\"mutation TracedReturnCreateExchange\",\"returnCreate\"," +
            "\"return\",\"exchangeLineItems\",\"nodes\",\"variant\"],\"extensions\":{\"code\":\"undefinedField\"," +
            "\"typeName\":\"ExchangeLineItem\",\"fieldName\":\"variant\"}}]}");
        assertThat(r.kind()).isEqualTo(ReturnsWriteResponse.Kind.DEFINITE);
        assertThat(r.reason()).isEqualTo("GraphQL validation [undefinedField]").doesNotContain("variant");

        assertThat(create("{\"errors\":[{\"message\":\"m\",\"extensions\":{\"code\":\"argumentNotAccepted\"}}," +
            "{\"message\":\"m\",\"extensions\":{\"code\":\"missingRequiredInputObjectAttribute\"}}],\"data\":null}").kind())
            .isEqualTo(ReturnsWriteResponse.Kind.DEFINITE);
    }

    @Test
    void c2_unknownOrMixedCode_orAnyData_staysAmbiguous() {
        assertThat(create("{\"errors\":[{\"message\":\"m\",\"extensions\":{\"code\":\"undefinedField\"}}," +
            "{\"message\":\"m\",\"extensions\":{\"code\":\"INTERNAL_SERVER_ERROR\"}}]}").kind())
            .isEqualTo(ReturnsWriteResponse.Kind.AMBIGUOUS);
        assertThat(create("{\"errors\":[{\"message\":\"m\"}]}").kind()).as("no code").isEqualTo(ReturnsWriteResponse.Kind.AMBIGUOUS);
        assertThat(create("{\"errors\":[{\"message\":\"m\",\"extensions\":{\"code\":\"undefinedField\"}}]," +
            "\"data\":{\"returnCreate\":null}}").kind()).as("data present").isEqualTo(ReturnsWriteResponse.Kind.AMBIGUOUS);
    }
}
