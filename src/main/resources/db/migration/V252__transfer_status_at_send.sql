-- ============================================================
-- V252 — Damaged pieces on transfers (B1, approved by Marawan 2026-12-01)
--
-- transfer_pieces.status_at_send: the piece's status when it was claimed onto the transfer —
-- 'available' or 'damaged' (a damaged piece may leave on a "send out and back" transfer only;
-- TransferService.claimAndSend is the ONE writer). NULL for rows written before V252 (all of them
-- left available — scan-out refused every other status). Reconcile, the Shopify send claim, the
-- Main reconcile target and PieceShopifyRules' departure rule read it: a piece sent damaged is left
-- out of the transfer's Shopify −N, and its reconcile outcomes are Back good / Still damaged / Lost.
--
-- transfer_pieces.outcome gains 'returned_damaged': a piece sent damaged that came back still
-- damaged (event transfer_returned_damaged — never 'condemned' / condemned_at_vendor, no vendor
-- attribution). Counted in transfer_lines.qty_condemned (the "came back damaged" counter), so every
-- outstanding-count formula is unchanged.
--
-- No RLS change: transfer_pieces already has ENABLE + FORCE RLS (V64) and plain table grants (no
-- column-level grants), so app_user reads and writes the new column like the others.
-- ============================================================

ALTER TABLE transfer_pieces
    ADD COLUMN status_at_send text CHECK (status_at_send IN ('available', 'damaged'));

COMMENT ON COLUMN transfer_pieces.status_at_send IS
    'The piece status when claimed onto the transfer (available | damaged); NULL = before V252 (available). '
    'Written only by TransferService.claimAndSend.';

ALTER TABLE transfer_pieces DROP CONSTRAINT transfer_pieces_outcome_check;
ALTER TABLE transfer_pieces ADD CONSTRAINT transfer_pieces_outcome_check
    CHECK (outcome IN ('returned_good', 'condemned', 'sold', 'lost', 'relocated', 'returned_damaged'));
