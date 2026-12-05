package com.traceability.admin.search;

import com.traceability.admin.search.IdentifierDetector.Interpretation;
import com.traceability.admin.search.IdentifierDetector.Kind;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A2a — the identifier-detection table (IdentifierDetector's javadoc). Each row: what the admin types →
 * every interpretation tried, with the exact value sent to the hatch.
 */
class IdentifierDetectorTest {

    private static List<Interpretation> d(String q) {
        return IdentifierDetector.detect(q);
    }

    private static Interpretation i(Kind k, String v) {
        return new Interpretation(k, v);
    }

    @Test
    void bareBostaAwb_isAwbOrderNumberShopifyIdAndGenericKey() {
        assertThat(d("445040939")).containsExactly(
                i(Kind.BOSTA_AWB, "445040939"), i(Kind.ORDER_NUMBER, "445040939"),
                i(Kind.SHOPIFY_ORDER, "gid://shopify/Order/445040939"), i(Kind.GENERIC_AWB, "445040939"));
    }

    @Test
    void hubPrefixedAndQrAndSpacedAndArabicAwb_normaliseToTheDigits() {
        assertThat(d("D-07-2944282510")).contains(i(Kind.BOSTA_AWB, "2944282510"));
        assertThat(d("BOSTA_8484805699")).contains(i(Kind.BOSTA_AWB, "8484805699"));
        assertThat(d("G - 0 2 - 8 4 8 4 8 0 5 6 9 9")).contains(i(Kind.BOSTA_AWB, "8484805699"));
        assertThat(d("٨٤٨٤٨٠٥٦٩٩")).contains(i(Kind.BOSTA_AWB, "8484805699"));
    }

    @Test
    void orderNumber_hashStrippedAndPrefixedAlike() {
        assertThat(d("#1043")).containsExactly(i(Kind.ORDER_NUMBER, "1043"));
        assertThat(d("1043")).containsExactly(i(Kind.ORDER_NUMBER, "1043"));
        assertThat(d("#R1001")).contains(i(Kind.ORDER_NUMBER, "R1001"));
    }

    @Test
    void shopifyGidAndNumericId() {
        assertThat(d("gid://shopify/Order/5551234567890")).containsExactly(
                i(Kind.SHOPIFY_ORDER, "gid://shopify/Order/5551234567890"));
        assertThat(d("5551234567890")).contains(i(Kind.SHOPIFY_ORDER, "gid://shopify/Order/5551234567890"));
    }

    @Test
    void pieceCodes_shortCodePcUlidAndArabicLayout() {
        assertThat(d("P000123")).contains(i(Kind.PIECE, "P000123"));
        assertThat(d("p000123")).contains(i(Kind.PIECE, "P000123"));
        assertThat(d("ح000123")).contains(i(Kind.PIECE, "P000123"));
        assertThat(d("pc-01hzx8k9q2m3n4p5r6s7t8v9w0")).contains(i(Kind.PIECE, "PC-01HZX8K9Q2M3N4P5R6S7T8V9W0"));
    }

    @Test
    void phone_anyTypedFormToTheV19Canonical_arabicDigitsIncluded() {
        assertThat(d("+20 101 234 5612")).containsExactly(i(Kind.PHONE, "01012345612"));
        assertThat(d("٠١٠١٢٣٤٥٦١٢")).contains(i(Kind.PHONE, "01012345612"));
        assertThat(d("00201012345612")).contains(i(Kind.PHONE, "01012345612"));
        assertThat(d("010-1234-5612")).contains(i(Kind.PHONE, "01012345612"));
        assertThat(d("0221234567")).doesNotContain(i(Kind.PHONE, "0221234567"));   // not a mobile
    }

    @Test
    void emailRrUuidShop() {
        assertThat(d(" Owner@Example.COM ")).containsExactly(i(Kind.EMAIL, "owner@example.com"));
        assertThat(d("rr-ab12cd")).containsExactly(i(Kind.RR, "RR-AB12CD"));
        assertThat(d("11111111-2222-3333-4444-555555555555")).containsExactly(
                i(Kind.UUID, "11111111-2222-3333-4444-555555555555"));
        assertThat(d("https://Alpha-Store.myshopify.com/admin")).containsExactly(
                i(Kind.SHOP_DOMAIN, "alpha-store.myshopify.com"));
        assertThat(d("admin.shopify.com/store/alpha-store/orders")).containsExactly(
                i(Kind.SHOP_DOMAIN, "alpha-store.myshopify.com"));
    }

    @Test
    void merchantName_likeEscaped() {
        assertThat(d("Snouts")).containsExactly(i(Kind.TENANT_NAME, "Snouts"));
        assertThat(d("50%_off")).contains(i(Kind.TENANT_NAME, "50\\%\\_off"));
    }

    @Test
    void blankOrTooLong_nothing() {
        assertThat(d("  ")).isEmpty();
        assertThat(d("x".repeat(201))).isEmpty();
        assertThat(d("a@b")).isEmpty();
    }
}
