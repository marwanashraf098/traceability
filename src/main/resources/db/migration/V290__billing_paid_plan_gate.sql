-- Paid plan gate (option (c), 2026-12-10) — the Free plan gate (V289) also opens for a PAID store (Plus, Pro) that
-- activated a plan its usage doesn't fit. Same switch (TRACED_BILLING_FREE_GATE_ENABLED), same steps, the plan's
-- own limits.
--
-- 1. billing_subscriptions.keep_required_at / keep_required_source — set when a paid plan was activated (first
--    payment or an upgrade) while the store was over one of its limits, or by ops; NULL = never gated as a paid
--    store (every row before this migration: a store already over its paid limits is NOT gated). Written only by
--    BillingSubscriptionWriter (markKeepRequired / clearKeepRequired). A later activation that fits clears it.
-- 2. billing_free_gates gains the plan it gates for (plan_code 'free' = the V289 Free gate, unchanged), the
--    owner's user and location picks (paid plans with more than one user / location), and two clear reasons:
--    'unmarked' (ops took keep-required off) and 'plan_changed' (another plan took over before it was applied).
--    For a paid gate free_since holds keep_required_at (the key of this gate).

ALTER TABLE billing_subscriptions
    ADD COLUMN keep_required_at     timestamptz,
    ADD COLUMN keep_required_source text CHECK (keep_required_source IN ('activation', 'ops')),
    ADD CONSTRAINT billing_subscriptions_keep_required_shape
        CHECK ((keep_required_at IS NULL) = (keep_required_source IS NULL));

ALTER TABLE billing_free_gates
    ADD COLUMN plan_code          text NOT NULL DEFAULT 'free' CHECK (plan_code IN ('free', 'plus', 'pro')),
    ADD COLUMN plan_interval      text CHECK (plan_interval IN ('month', 'year')),
    ADD COLUMN plan_version       integer,
    ADD COLUMN kept_user_ids      uuid[],
    ADD COLUMN kept_location_ids  uuid[],
    ADD CONSTRAINT billing_free_gates_paid_plan_shape
        CHECK ((plan_code = 'free') = (plan_interval IS NULL AND plan_version IS NULL));

ALTER TABLE billing_free_gates DROP CONSTRAINT billing_free_gates_cleared_reason_check;
ALTER TABLE billing_free_gates ADD CONSTRAINT billing_free_gates_cleared_reason_check
    CHECK (cleared_reason IN ('paid', 'within_limits', 'unmarked', 'plan_changed'));

COMMENT ON COLUMN billing_subscriptions.keep_required_at IS
    'Paid plan gate (2026-12-10): a paid plan activated while over its limits (or ops). Written only by '
    'BillingSubscriptionWriter.';
COMMENT ON COLUMN billing_free_gates.plan_code IS
    'The plan the gate keeps the store within: free (V289) or a paid plan whose keep is required.';
