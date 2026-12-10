package com.traceability.inventory;

import java.util.UUID;

/**
 * Called by {@link TransferService} right after a piece came back GOOD from a returning transfer (out_on_transfer →
 * available at the main warehouse, the existing Shopify +1 decision already made), in the same transaction. The one
 * implementation is the plan keep step (billing.keep.PlanKeep): a piece coming back from a location the plan archived
 * is held there and then (available → plan_held). Optional — absent in slices without billing.
 */
public interface TransferArrivalHook {
    void arrivedGood(UUID tenantId, UUID transferId, String pieceId);
}
