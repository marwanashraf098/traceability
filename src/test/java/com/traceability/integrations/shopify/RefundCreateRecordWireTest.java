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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Returns → Shopify R3 (2026-12-07) — the refund RECORD on the wire.
 * <ul>
 *   <li>w1 the exact request: refundCreate @idempotent(key), input = orderId, notify false, the note, refundMethods [],
 *       ONE transaction {orderId, kind REFUND, gateway, amount "900.00", parentId}; nothing else (no refundLineItems,
 *       shipping, refundDuties, allowOverRefunding, discrepancyReason); ONE request</li>
 *   <li>w2 OK → the refund id in the payload; userErrors → DEFINITE; HTTP 502 → AMBIGUOUS; 403 → ACCESS_DENIED</li>
 *   <li>w3 a non-positive amount / no parent / no key is refused before any request</li>
 *   <li>p1 orderPaymentState reads transactions (kind, status, gateway, manualPaymentGateway, amount, parent) and
 *       refunds (id, note)</li>
 * </ul>
 */
class RefundCreateRecordWireTest {

    private static final ObjectMapper M = new ObjectMapper();
    private final List<JsonNode> bodies = new ArrayList<>();
    private final Deque<Object[]> answers = new ArrayDeque<>();

    private ShopifyReturnsWriteGatewayImpl gw() {
        ClientHttpRequestInterceptor i = (request, body, execution) -> {
            bodies.add(M.readTree(new String(body, StandardCharsets.UTF_8)));
            Object[] a = answers.isEmpty() ? new Object[] { HttpStatus.OK, "{}" } : answers.poll();
            MockClientHttpResponse resp = new MockClientHttpResponse(((String) a[1]).getBytes(StandardCharsets.UTF_8),
                (HttpStatus) a[0]);
            resp.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return resp;
        };
        ShopifyHttpGateway http = new ShopifyHttpGateway(RestClient.builder().requestInterceptor(i), M, "2026-04", "id", "secret");
        return new ShopifyReturnsWriteGatewayImpl(http, M);
    }

    private ReturnsWriteResponse send() {
        return gw().refundCreateRecord("s.myshopify.com", "t", "gid://shopify/Order/1", "gid://shopify/OrderTransaction/9",
            "Cash on Delivery (COD)", new BigDecimal("900"), "Refunded outside Shopify via Traced RR-ABCDEF · ref 1a2b3c4d",
            "traced-refund-1a2b3c4d-0000-4000-8000-000000000001");
    }

    @Test
    void w1_exactRequest() {
        answers.add(new Object[] { HttpStatus.OK,
            "{\"data\":{\"refundCreate\":{\"refund\":{\"id\":\"gid://shopify/Refund/5\"},\"userErrors\":[]}}}" });
        ReturnsWriteResponse r = send();
        assertThat(bodies).hasSize(1);
        JsonNode b = bodies.get(0);
        String q = b.path("query").asText();
        assertThat(q).contains("refundCreate(input: $input) @idempotent(key: $key)");
        assertThat(b.path("variables").path("key").asText()).isEqualTo("traced-refund-1a2b3c4d-0000-4000-8000-000000000001");
        JsonNode input = b.path("variables").path("input");
        List<String> keys = new ArrayList<>();
        input.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("orderId", "notify", "note", "refundMethods", "transactions");
        assertThat(input.path("notify").asBoolean(true)).isFalse();
        assertThat(input.path("note").asText()).isEqualTo("Refunded outside Shopify via Traced RR-ABCDEF · ref 1a2b3c4d");
        assertThat(input.path("refundMethods").isArray()).isTrue();
        assertThat(input.path("refundMethods")).isEmpty();
        assertThat(input.path("transactions")).hasSize(1);
        JsonNode t = input.path("transactions").get(0);
        List<String> tk = new ArrayList<>();
        t.fieldNames().forEachRemaining(tk::add);
        assertThat(tk).containsExactlyInAnyOrder("orderId", "kind", "gateway", "amount", "parentId");
        assertThat(t.path("kind").asText()).isEqualTo("REFUND");
        assertThat(t.path("gateway").asText()).isEqualTo("Cash on Delivery (COD)");
        assertThat(t.path("amount").asText()).isEqualTo("900.00");
        assertThat(t.path("parentId").asText()).isEqualTo("gid://shopify/OrderTransaction/9");
        assertThat(t.path("orderId").asText()).isEqualTo("gid://shopify/Order/1");
        assertThat(r.ok()).isTrue();
        assertThat(r.payload().path("refund").path("id").asText()).isEqualTo("gid://shopify/Refund/5");
    }

    @Test
    void w2_classification() {
        answers.add(new Object[] { HttpStatus.OK, "{\"data\":{\"refundCreate\":{\"refund\":null,\"userErrors\":"
            + "[{\"field\":[\"transactions\"],\"message\":\"Refund amount is greater than net payment received\"}]}}}" });
        assertThat(send().definite()).isTrue();
        answers.add(new Object[] { HttpStatus.BAD_GATEWAY, "{}" });
        assertThat(send().ambiguous()).isTrue();
        answers.add(new Object[] { HttpStatus.FORBIDDEN, "{}" });
        assertThat(send().denied()).isTrue();
        assertThat(bodies).hasSize(3);
    }

    @Test
    void w3_refusedBeforeAnyRequest() {
        var g = gw();
        assertThatThrownBy(() -> g.refundCreateRecord("s.myshopify.com", "t", "gid://shopify/Order/1", "p", "COD",
            BigDecimal.ZERO, "n", "k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> g.refundCreateRecord("s.myshopify.com", "t", "gid://shopify/Order/1", null, "COD",
            BigDecimal.TEN, "n", "k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> g.refundCreateRecord("s.myshopify.com", "t", "gid://shopify/Order/1", "p", "COD",
            BigDecimal.TEN, "n", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(bodies).isEmpty();
    }

    @Test
    void p1_paymentStateRead() {
        answers.add(new Object[] { HttpStatus.OK, "{\"data\":{\"order\":{\"id\":\"gid://shopify/Order/1\",\"transactions\":["
            + "{\"id\":\"T1\",\"kind\":\"SALE\",\"status\":\"SUCCESS\",\"gateway\":\"Cash on Delivery (COD)\","
            + "\"manualPaymentGateway\":true,\"amountSet\":{\"shopMoney\":{\"amount\":\"699.95\"}},\"parentTransaction\":null},"
            + "{\"id\":\"T2\",\"kind\":\"REFUND\",\"status\":\"SUCCESS\",\"gateway\":\"Cash on Delivery (COD)\","
            + "\"manualPaymentGateway\":true,\"amountSet\":{\"shopMoney\":{\"amount\":\"100.0\"}},\"parentTransaction\":{\"id\":\"T1\"}}],"
            + "\"refunds\":[{\"id\":\"R1\",\"note\":\"Refunded outside Shopify via Traced RR-ABCDEF · ref 1a2b3c4d\"}]}}}" });
        var ps = gw().orderPaymentState("s.myshopify.com", "t", "gid://shopify/Order/1");
        assertThat(ps.transactions()).hasSize(2);
        assertThat(ps.transactions().get(0)).isEqualTo(new ShopifyReturnsWriteGateway.PaymentTx("T1", "SALE", "SUCCESS",
            "Cash on Delivery (COD)", true, new BigDecimal("699.95"), null));
        assertThat(ps.transactions().get(1).parentId()).isEqualTo("T1");
        assertThat(ps.refunds()).containsExactly(new ShopifyReturnsWriteGateway.OrderRefund("R1",
            "Refunded outside Shopify via Traced RR-ABCDEF · ref 1a2b3c4d"));
        String q = bodies.get(0).path("query").asText();
        assertThat(q).contains("manualPaymentGateway").contains("parentTransaction").contains("refunds(first: 50)")
            .doesNotContain("mutation");
    }
}
