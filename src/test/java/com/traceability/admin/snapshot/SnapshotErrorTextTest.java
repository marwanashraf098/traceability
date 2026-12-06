package com.traceability.admin.snapshot;

import static org.assertj.core.api.Assertions.assertThat;

import com.traceability.admin.stock.StockSyncFacts;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A3p: the stored stock-sync error is scrubbed of credentials / query strings and capped at 300 chars. */
class SnapshotErrorTextTest {

    @Test
    void s1_tokensAndQueryStringsStripped() {
        String in = "401 from https://x.myshopify.com/admin/api/2026-04/graphql.json?access_token=abc123&x=1 "
                + "token shpat_0123456789abcdef shpca_ZZZ999 Authorization: Bearer eyJhbGciOi.payload.sig "
                + "X-Shopify-Access-Token=shpua_secret api_key: k-123";
        String out = SnapshotErrorText.scrub(in);
        assertThat(out).doesNotContain("abc123", "shpat_0123", "shpca_ZZZ", "eyJhbGciOi", "shpua_secret", "k-123",
                "x=1");
        assertThat(out).contains("401 from https://x.myshopify.com/admin/api/2026-04/graphql.json?[redacted]",
                "Bearer [redacted]");
    }

    @Test
    void s2_plainMessagesUnchanged_nullStaysNull() {
        assertThat(SnapshotErrorText.scrub("Inventory level not active at location")).isEqualTo(
                "Inventory level not active at location");
        assertThat(SnapshotErrorText.scrub("Is this right? yes")).isEqualTo("Is this right? yes");
        assertThat(SnapshotErrorText.scrub(null)).isNull();
    }

    @Test
    void s3_cappedAt300() {
        assertThat(SnapshotErrorText.scrub("x".repeat(1000))).hasSize(300);
    }

    @Test
    void s4_storedStockRowIsScrubbed() {
        var s = new StockSyncFacts.Summary(true, "connected", true, null, null, Map.of(), Map.of(),
                new StockSyncFacts.LastError("adjustment", Instant.EPOCH, "ShopifyException",
                        "failed ?access_token=shpat_abc Bearer xyz"), true, 0, null);
        var stripped = TenantSnapshots.strip(s);
        assertThat(stripped.lastError().message()).doesNotContain("shpat_abc", "xyz");
        assertThat(stripped.lastError().errorClass()).isEqualTo("ShopifyException");
        assertThat(TenantSnapshots.strip((StockSyncFacts.Summary) null)).isNull();
    }
}
