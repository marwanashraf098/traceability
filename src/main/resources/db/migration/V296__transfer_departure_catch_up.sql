-- Transfer departure catch-up (approved by Marawan 2026-12-12, Allshades).
--
-- A send-and-back trip's send claim leaves a piece out of its −N when the piece's arrival had not reached Shopify yet
-- (payload.excluded, arrival_not_counted). When that arrival reaches Shopify later — a receiving retry, or the variant
-- remap's +N — Shopify counts the piece at the Traced Main location while it is physically away. A catch-up claim is
-- the missing departure for those pieces: a second transfer_shopify_syncs row of the same transfer, kind 'catch_up',
-- sent through the same TransferShopifySync push (pushTransferOut, one attempt, claim-before-call), so every rule that
-- asks "did this piece's departure reach Shopify" (RETURN_COUNTED_SQL, Main reconcile's away count) sees it.
--   kind  'send'      the transfer's own send claim (one per first send, one per bazar top-up batch — unchanged)
--         'catch_up'  a catch-up for named pieces of that transfer; never carries a batch; any number per transfer
--                     (TransferShopifySync.claimCatchUp refuses a piece already in a live catch-up)

ALTER TABLE transfer_shopify_syncs
    ADD COLUMN kind text NOT NULL DEFAULT 'send' CHECK (kind IN ('send', 'catch_up')),
    ADD CONSTRAINT transfer_shopify_syncs_catch_up_no_batch CHECK (kind = 'send' OR batch_id IS NULL);

-- One claim per first send stays the rule — for send claims only.
DROP INDEX ux_transfer_shopify_syncs_first_send;
CREATE UNIQUE INDEX ux_transfer_shopify_syncs_first_send ON transfer_shopify_syncs (transfer_id)
    WHERE batch_id IS NULL AND kind = 'send';

CREATE INDEX ix_transfer_shopify_syncs_catch_up ON transfer_shopify_syncs (tenant_id, transfer_id)
    WHERE kind = 'catch_up';

COMMENT ON COLUMN transfer_shopify_syncs.kind IS
    'send = the transfer''s own send claim (per first send / per bazar batch); catch_up = a later departure for pieces '
    'the send left out because their arrival had not reached Shopify (TransferShopifySync.claimCatchUp).';
