package com.traceability;

import com.traceability.integrations.shopify.ShopifyStoreDisconnectedException;
import com.traceability.integrations.shopify.ShopifyStoreNeedsReauthException;
import com.traceability.web.CorrelationIdFilter;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S0 (2026-11-29) — a provider's response body (here Shopify's client-credentials rejection, which
 * ShopifyHttpGateway puts into the exception message) never reaches the client: the body carries a
 * fixed message + the correlation id (= X-Request-Id); the detail stays in the log.
 */
class ProviderErrorBodyTest {

    static final String PROVIDER_BODY = "{\"errors\":\"shop-internal-detail-XYZ\"}";

    @RestController
    static class Thrower {
        @GetMapping("/t/reauth")
        void reauth() {
            throw new ShopifyStoreNeedsReauthException("a.myshopify.com",
                "Shopify rejected client-credentials exchange with 400 BAD_REQUEST: " + PROVIDER_BODY);
        }

        @GetMapping("/t/disconnected")
        void disconnected() {
            throw new ShopifyStoreDisconnectedException("a.myshopify.com", "detail " + PROVIDER_BODY);
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Thrower())
        .setControllerAdvice(new ApiExceptionHandler())
        .addFilters(new CorrelationIdFilter())
        .build();

    @Test
    void e1_reauth_noProviderBody_genericMessage_correlationId() throws Exception {
        MvcResult r = mvc.perform(get("/t/reauth"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error").value("SHOPIFY_NEEDS_REAUTH"))
            .andExpect(jsonPath("$.message").value(ApiExceptionHandler.REAUTH_MESSAGE))
            .andExpect(jsonPath("$.shop").value("a.myshopify.com"))
            .andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(body).doesNotContain("shop-internal-detail-XYZ").doesNotContain("client-credentials");
        String rid = r.getResponse().getHeader(CorrelationIdFilter.REQUEST_ID_HEADER);
        assertThat(rid).isNotBlank();
        assertThat(body).contains("\"correlationId\":\"" + rid + "\"");
    }

    @Test
    void e2_disconnected_noProviderBody_genericMessage_correlationId() throws Exception {
        MvcResult r = mvc.perform(get("/t/disconnected").header(CorrelationIdFilter.REQUEST_ID_HEADER, "rid-123"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.error").value("SHOPIFY_STORE_DISCONNECTED"))
            .andExpect(jsonPath("$.message").value(ApiExceptionHandler.DISCONNECTED_MESSAGE))
            .andExpect(jsonPath("$.correlationId").value("rid-123"))
            .andReturn();
        assertThat(r.getResponse().getContentAsString()).doesNotContain("shop-internal-detail-XYZ");
    }
}
