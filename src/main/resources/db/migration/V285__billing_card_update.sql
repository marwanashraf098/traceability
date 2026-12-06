-- Kashier — "Change card" for an ACTIVE subscriber (2026-12-06).
--
-- The owner opens Kashier's hosted page for a 1.00 EGP card check (kind 'card_verify', reserved since V251): the new
-- card is saved, the old one is soft-deleted (its token deleted at Kashier after commit), renewals use the new card.
-- Plan, anchor and period are never touched. The 1.00 EGP is kept (no refund) and gets a receipt of kind 'card_check'.
--
-- 1. A card check pays no period and no plan: no period_id / plan / proration columns, a positive amount, and once it
--    is past its creation (not 'queued' — the column default —, 'pending' before the session is stored, or 'failed'
--    because the session was never created) it carries its Kashier session.
-- 2. At most ONE card check in flight per tenant.
-- 3. Receipts: kind 'card_check'.

ALTER TABLE billing_charge_attempts ADD CONSTRAINT billing_charge_attempts_card_verify_shape CHECK (
    kind <> 'card_verify' OR (
        period_id IS NULL AND plan_code IS NULL AND interval IS NULL AND plan_version IS NULL
        AND covers_from IS NULL AND covers_to IS NULL
        AND amount_minor > 0
        AND (status IN ('queued', 'pending', 'failed') OR kashier_session_id IS NOT NULL)));

CREATE UNIQUE INDEX billing_charge_attempts_one_card_verify_in_flight
    ON billing_charge_attempts (tenant_id)
    WHERE kind = 'card_verify' AND status IN ('pending', 'failed_ambiguous', 'needs_review');

-- The sweep (BillingAttemptSweepJob) reads pending card checks by age, like first / recovery attempts.
CREATE INDEX billing_charge_attempts_card_verify_pending_idx
    ON billing_charge_attempts (created_at) WHERE kind = 'card_verify' AND status = 'pending';

ALTER TABLE billing_receipts DROP CONSTRAINT billing_receipts_kind_check;
ALTER TABLE billing_receipts ADD CONSTRAINT billing_receipts_kind_check
    CHECK (kind IN ('first', 'renewal', 'proration', 'card_check'));
