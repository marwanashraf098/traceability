package com.traceability.integrations.shopify;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Shopify requirement 2.2.2, PR 1 / S4: the consent URL Traced builds for its own OAuth starts (the owner's Reconnect,
 * a non-embedded open from the Shopify admin). Under Shopify's legacy install flow optional scopes can't be requested
 * with the optional_scopes URL, and Shopify grants exactly the scopes the consent URL lists, so the URL carries the
 * optional scopes the stored token already holds (read_markets) plus read_markets when the owner asked for it.
 * Managed install (the flag off) is byte-identical to before.
 *
 *   c1 extra scopes are appended once each, never one already declared   c2 flag off: identical, no store read
 *   c3 flag on: a held read_markets is kept                              c4 flag on: withMarkets adds read_markets
 *   c5 flag on, neither: the declared scopes only (same as before)       c6 flag on, both: read_markets once
 *
 * Revert check: consentUrlFor returning buildConsentUrl(shop, nonce) unconditionally → c3, c4, c6 red.
 */
class ShopifyLegacyConsentUrlTest {

    static final String DECLARED = "read_products,read_orders,write_inventory";
    static final String SHOP = "legacy-c.myshopify.com";

    private ShopifyOAuthService service(boolean legacy, List<String> held) {
        ShopifyOAuthService real = new ShopifyOAuthService(null, null, null, null, null, null, null, null, null, null,
            "cid", "secret", DECLARED, "https://app.test/api/v1/shopify/oauth/callback", "https://app.test", "traced");
        ReflectionTestUtils.setField(real, "legacyInstallFlow", legacy);
        ShopifyOAuthService s = spy(real);
        doReturn(held).when(s).optionalScopesHeld(anyString());
        return s;
    }

    private static String scope(String url) {
        return url.replaceAll(".*[?&]scope=([^&]+).*", "$1");
    }

    @Test
    void c1_extraScopes_appendedOnce_neverADeclaredOne() {
        ShopifyOAuthService s = service(true, List.of());
        String url = s.buildConsentUrl(SHOP, "n1", List.of("read_markets", "read_orders", "read_markets", " "));
        assertThat(scope(url)).isEqualTo(DECLARED + ",read_markets");
        assertThat(url).startsWith("https://" + SHOP + "/admin/oauth/authorize?client_id=cid&scope=")
            .endsWith("&redirect_uri=https://app.test/api/v1/shopify/oauth/callback&state=n1");
    }

    @Test
    void c2_flagOff_identicalToBefore_noStoreRead() {
        ShopifyOAuthService s = service(false, List.of("read_markets"));
        assertThat(s.consentUrlFor(SHOP, "n2", true)).isEqualTo(s.buildConsentUrl(SHOP, "n2"));
        assertThat(s.consentUrlFor(SHOP, "n2", false)).isEqualTo(s.buildConsentUrl(SHOP, "n2"));
        assertThat(scope(s.buildConsentUrl(SHOP, "n2"))).isEqualTo(DECLARED);
        verify(s, never()).optionalScopesHeld(anyString());
    }

    @Test
    void c3_flagOn_heldReadMarkets_isKept() {
        assertThat(scope(service(true, List.of("read_markets")).consentUrlFor(SHOP, "n3", false)))
            .isEqualTo(DECLARED + ",read_markets");
    }

    @Test
    void c4_flagOn_withMarkets_addsReadMarkets() {
        assertThat(scope(service(true, List.of()).consentUrlFor(SHOP, "n4", true)))
            .isEqualTo(DECLARED + ",read_markets");
    }

    @Test
    void c5_flagOn_neither_declaredScopesOnly() {
        ShopifyOAuthService s = service(true, List.of());
        assertThat(s.consentUrlFor(SHOP, "n5", false)).isEqualTo(s.buildConsentUrl(SHOP, "n5"));
    }

    @Test
    void c6_flagOn_heldAndAsked_readMarketsOnce() {
        assertThat(scope(service(true, List.of("read_markets")).consentUrlFor(SHOP, "n6", true)))
            .isEqualTo(DECLARED + ",read_markets");
    }
}
