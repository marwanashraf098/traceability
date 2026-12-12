package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.integrations.shopify.ShopifyGateway.StoredTokenCheck;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shopify 2.2.2 PR 1, decision 6: the one cheap Admin API call ({@code shop { id }}) the App URL makes with a stored
 * token. Three outcomes, each a single HTTP attempt (a retry here would only delay the merchant's redirect):
 *
 *   w1 2xx with data.shop.id            → VALID   (open the app)
 *   w2 401                              → INVALID (needs_reauth + code flow)
 *   w3 5xx / timeout / 403 / no shop id → UNKNOWN (open the app, never start a flow)
 */
class StoredTokenCheckWireTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String SHOP = "check.myshopify.com";

    private final List<JsonNode> sent = new ArrayList<>();
    private final List<String> tokens = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();

    private ShopifyHttpGateway gateway(HttpStatus status, String body) {
        return gateway((request, b, execution) -> {
            calls.incrementAndGet();
            assertThat(request.getURI().toString()).isEqualTo("https://" + SHOP + "/admin/api/2026-04/graphql.json");
            tokens.add(request.getHeaders().getFirst("X-Shopify-Access-Token"));
            sent.add(M.readTree(new String(b, StandardCharsets.UTF_8)));
            MockClientHttpResponse r = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
            r.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return r;
        });
    }

    private ShopifyHttpGateway gateway(ClientHttpRequestInterceptor interceptor) {
        return new ShopifyHttpGateway(RestClient.builder(), RestClient.builder().requestInterceptor(interceptor), M,
            "2026-04", "cid", "csecret");
    }

    @Test
    void w1_shopIdReturned_isValid() {
        StoredTokenCheck r = gateway(HttpStatus.OK, "{\"data\":{\"shop\":{\"id\":\"gid://shopify/Shop/1\"}}}")
            .checkStoredToken(SHOP, "shpat_stored");
        assertThat(r).isEqualTo(StoredTokenCheck.VALID);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(tokens).containsExactly("shpat_stored");
        assertThat(sent.get(0).path("query").asText()).contains("shop").contains("id");
    }

    @Test
    void w2_401_isInvalid() {
        StoredTokenCheck r = gateway(HttpStatus.UNAUTHORIZED,
                "{\"errors\":\"[API] Invalid API key or access token (unrecognized login or wrong password)\"}")
            .checkStoredToken(SHOP, "shpat_revoked");
        assertThat(r).isEqualTo(StoredTokenCheck.INVALID);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void w3_5xx_isUnknown_oneAttempt() {
        assertThat(gateway(HttpStatus.BAD_GATEWAY, "{}").checkStoredToken(SHOP, "t")).isEqualTo(StoredTokenCheck.UNKNOWN);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void w3_timeout_isUnknown_oneAttempt() {
        StoredTokenCheck r = gateway((request, b, execution) -> {
            calls.incrementAndGet();
            throw new SocketTimeoutException("read timed out");
        }).checkStoredToken(SHOP, "t");
        assertThat(r).isEqualTo(StoredTokenCheck.UNKNOWN);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void w3_403_isUnknown_notInvalid() {
        assertThat(gateway(HttpStatus.FORBIDDEN, "{\"errors\":\"forbidden\"}").checkStoredToken(SHOP, "t"))
            .isEqualTo(StoredTokenCheck.UNKNOWN);
    }

    @Test
    void w3_noShopId_isUnknown() {
        assertThat(gateway(HttpStatus.OK, "{\"errors\":[{\"message\":\"Throttled\"}]}").checkStoredToken(SHOP, "t"))
            .isEqualTo(StoredTokenCheck.UNKNOWN);
    }

    @Test
    void w3_connectionRefused_isUnknown() {
        StoredTokenCheck r = gateway((request, b, execution) -> { throw new IOException("Connection refused"); })
            .checkStoredToken(SHOP, "t");
        assertThat(r).isEqualTo(StoredTokenCheck.UNKNOWN);
    }
}
