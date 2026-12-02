-- Kashier billing S5 — the renewal engine (charges a saved card on the subscription's anchor day).
--
-- 1. billing_subscriptions.anchor_at — the start of the first paid period. Every period boundary is computed FROM
--    it in Africa/Cairo (same day of month / year, clamped to the month's end, same local time of day), never by
--    chaining "+1 month" onto the previous end (31 Jan → 28 Feb → 28 Mar drift). Nullable: a renewal falls back to
--    current_period_start when it is missing. Backfilled for the paid rows that exist (prod: 1, test mode).
-- 2. billing_charge_attempts:
--    - payment_method_id: which saved card a renewal charged (receipts, audit). Composite FK on the tenant.
--    - reconcile_checks / last_checked_at: the renewal reconciler's NOT_FOUND bookkeeping (24 h, then needs_review).
--    - (no index change) a renewal is claimed as 'pending' with send_started_at NULL (committed) — V251's
--      one-in-flight-per-period unique already covers 'pending' — then the ONE sender stamps send_started_at
--      (conditional UPDATE, committed) and only then calls Kashier. 'pending' + send_started_at NULL = provably never
--      sent.
--    (A renewal attempt always names its period — V251's period_shape CHECK. BillingRenewalService also always writes
--    the plan and the card; that is not a CHECK, so V251-era rows stay valid.)
--    - index for the reconciler.
-- 3. billing_payment_methods: (id, tenant_id) unique, for the composite FK.

ALTER TABLE billing_subscriptions ADD COLUMN anchor_at timestamptz;

UPDATE billing_subscriptions
   SET anchor_at = current_period_start
 WHERE state IN ('active', 'past_due') AND anchor_at IS NULL AND current_period_start IS NOT NULL;

ALTER TABLE billing_payment_methods
    ADD CONSTRAINT billing_payment_methods_id_tenant_key UNIQUE (id, tenant_id);

ALTER TABLE billing_charge_attempts
    ADD COLUMN payment_method_id uuid,
    ADD COLUMN reconcile_checks  integer NOT NULL DEFAULT 0 CHECK (reconcile_checks >= 0),
    ADD COLUMN last_checked_at   timestamptz,
    ADD CONSTRAINT billing_charge_attempts_payment_method_fk FOREIGN KEY (payment_method_id, tenant_id)
        REFERENCES billing_payment_methods (id, tenant_id);

CREATE INDEX billing_charge_attempts_renewal_open_idx
    ON billing_charge_attempts (created_at)
 WHERE kind = 'renewal' AND status IN ('pending', 'failed_ambiguous');

COMMENT ON COLUMN billing_subscriptions.anchor_at IS
    'S5: start of the first paid period; renewal boundaries are computed from it in Africa/Cairo (BillingPeriods).';
