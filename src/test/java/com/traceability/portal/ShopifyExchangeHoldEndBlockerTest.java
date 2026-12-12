package com.traceability.portal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** R4a — the end blocker exchange_fo_open: an open hold row holds the return's close / cancel in Shopify. */
class ShopifyExchangeHoldEndBlockerTest {

    @Test
    void e1_openHold_blocksTheEnd_noHold_doesNot() {
        List<ShopifyReturnSyncService.Item> done = List.of(
            new ShopifyReturnSyncService.Item(UUID.randomUUID(), "done", true, null, null));
        assertThat(ShopifyReturnSyncRules.endBlockers(null, done, null, null, true))
            .containsExactly(ShopifyExchangeHoldRules.BLOCKER_EXCHANGE_FO_OPEN);
        assertThat(ShopifyReturnSyncRules.endBlockers(null, done, null, null, false)).isEmpty();
        // the R2 / R3 overloads never add it (no hold known there)
        assertThat(ShopifyReturnSyncRules.endBlockers(null, done, null)).isEmpty();
        assertThat(ShopifyReturnSyncRules.endBlockers(null, done, null, List.of())).isEmpty();
    }

    @Test
    void e2_withAPendingItem_bothBlockersInOrder() {
        List<ShopifyReturnSyncService.Item> awaiting = List.of(
            new ShopifyReturnSyncService.Item(UUID.randomUUID(), "awaiting", false, null, null));
        assertThat(ShopifyReturnSyncRules.endBlockers(null, awaiting, null, null, true))
            .containsExactly(ShopifyReturnSyncRules.BLOCKER_ITEM_PENDING, ShopifyExchangeHoldRules.BLOCKER_EXCHANGE_FO_OPEN);
    }
}
