package com.traceability.portal;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R2 (2026-12-06) — {@link ShopifyReturnSyncRules#endBlockers}, THE "may this Shopify return be closed / cancelled
 * now?" rule, on its own (no DB, no Shopify). The flows that use it are ShopifyReturnEndR2Test.
 *
 * <pre>
 *   b1  an item still awaited, or back but not graded → item_pending (R2's only reason)
 *   b2  done / not_coming items, or none at all → nothing blocks
 *   b3  every input may be null (the pre-read call has no ret, the drawer no ctx) → never throws, same answer
 *   b4  endStuck: unconfirmed, refused, or out of automatic attempts — and only those
 * </pre>
 */
class ShopifyReturnEndBlockersTest {

    static ShopifyReturnSyncService.Item item(String status) {
        return new ShopifyReturnSyncService.Item(UUID.randomUUID(), status,
            "done".equals(status), "gid://shopify/LineItem/1", "wrong_size");
    }

    @Test
    void b1_awaitingOrArrived_itemPending() {
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(item("awaiting")), null))
            .containsExactly(ShopifyReturnSyncRules.BLOCKER_ITEM_PENDING);
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(item("done"), item("arrived")), null))
            .containsExactly("item_pending");
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(item("awaiting"), item("arrived")), null))
            .as("one reason, however many items wait").containsExactly("item_pending");
    }

    @Test
    void b2_doneNotComingOrNone_nothingBlocks() {
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(item("done"), item("not_coming")), null)).isEmpty();
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(), null)).isEmpty();
    }

    @Test
    void b3_nullInputs_neverThrow_sameAnswerWithARead() {
        assertThat(ShopifyReturnSyncRules.endBlockers(null, null, null)).isEmpty();
        var ret = new ObjectMapper().createObjectNode().put("status", "OPEN");
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(item("awaiting")), ret)).containsExactly("item_pending");
        assertThat(ShopifyReturnSyncRules.endBlockers(null, List.of(item("done")), ret)).isEmpty();
    }

    @Test
    void b4_endStuck_onlyUnconfirmedRefusedOrExhausted() {
        assertThat(ShopifyReturnSyncRules.endStuck("failed_ambiguous", 1)).isTrue();
        assertThat(ShopifyReturnSyncRules.endStuck("needs_review", 1)).isTrue();
        assertThat(ShopifyReturnSyncRules.endStuck("failed", ShopifyReturnSyncRules.MAX_ATTEMPTS)).isTrue();
        assertThat(ShopifyReturnSyncRules.endStuck("failed", ShopifyReturnSyncRules.MAX_ATTEMPTS - 1)).isFalse();
        for (String s : List.of("pending", "applied", "skipped", "resolved")) {
            assertThat(ShopifyReturnSyncRules.endStuck(s, 9)).as(s).isFalse();
        }
    }
}
