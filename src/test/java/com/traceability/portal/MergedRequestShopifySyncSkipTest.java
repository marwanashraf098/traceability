package com.traceability.portal;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Merge exchange requests (2026-12-01) — S5b never syncs a request that was merged into another one (its items moved to
 * the survivor, which is synced on its own approval). A merged request is 'closed'; without the guard a merged request
 * carrying a decided_at would be created in Shopify and then closed there.
 */
class MergedRequestShopifySyncSkipTest {

    private static ShopifyReturnSyncService.Ctx ctx(String status, boolean merged) {
        Instant since = Instant.parse("2026-11-01T00:00:00Z");
        return new ShopifyReturnSyncService.Ctx(UUID.randomUUID(), UUID.randomUUID(), "RR-ABCDEF", status, "exchange",
            UUID.randomUUID(), since.plusSeconds(60), since.plusSeconds(120), true, since, null, 0, null, null, null, null,
            "gid://shopify/Order/1", UUID.randomUUID(), "shop.myshopify.com", "connected", "write_returns", merged);
    }

    @Test
    void s1_mergedClosedRequest_neverApplies_sameRequestNotMerged_applies() {
        assertThat(ShopifyReturnSyncService.applies(ctx("closed", true))).as("merged").isFalse();
        assertThat(ShopifyReturnSyncService.applies(ctx("closed", false))).as("positive control: a closed request ends its return").isTrue();
        assertThat(ShopifyReturnSyncService.applies(ctx("approved", false))).isTrue();
    }

    @Test
    void s2_sweepSelection_excludesMergedRequests() throws Exception {
        String src = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
            "src/main/java/com/traceability/portal/ShopifyReturnSyncService.java")));
        assertThat(src).contains("\"  AND rr.merged_into_request_id IS NULL \" +");
    }
}
