-- ============================================================
-- V286 — Returns → Shopify R3 (2026-12-07): a refund recorded in Traced is also recorded in Shopify.
--
-- shopify_return_actions gets a fifth action, 'refund': ONE claim row per return_refunds row that isn't voided
-- (unit_key = the return_refunds id as text), same states and claim-before-call rules as process / close. The refund
-- is a RECORD only (refundCreate with a manual-gateway REFUND transaction, no lines, no restock, no notification):
-- Traced never moves money.
--   return_refund_id   the return_refunds row this claim records (unit_key carries the same id)
--   amount             what was sent (the row's amount), for the read-back of an unconfirmed answer
--   shopify_refund_gid the Refund Shopify created (or that the read-back found by the note marker)
-- ============================================================

ALTER TABLE shopify_return_actions DROP CONSTRAINT shopify_return_actions_action_check;
ALTER TABLE shopify_return_actions ADD CONSTRAINT shopify_return_actions_action_check
    CHECK (action IN ('process', 'remove', 'cancel', 'close', 'refund'));

ALTER TABLE shopify_return_actions
    ADD COLUMN return_refund_id   uuid          REFERENCES return_refunds(id) ON DELETE CASCADE,
    ADD COLUMN amount             numeric(12,2) CHECK (amount > 0),
    ADD COLUMN shopify_refund_gid text,
    ADD CONSTRAINT shopify_return_actions_refund_shape
        CHECK ((action = 'refund') = (return_refund_id IS NOT NULL));
