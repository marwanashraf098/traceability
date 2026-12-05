-- Kashier S8 — the free trial (2026-12-05; S8 Step 0 decisions 1–12).
--
-- A tenant's trial is 2 weeks of Max, no card, from tenant creation, ending at BillingLaunch.trialEndsAt =
-- paidStartDate (max(2026-12-10, Cairo signup date + 14)) at 00:00 Cairo — the date the paid plans announcement
-- promised. One trial per Shopify shop domain (billing_trial_claims, V251), claimed at the first Shopify link.
--
-- 1. billing_subscriptions: trial history columns. trial_ends_at (V251) stays the live end; these survive the move to
--    Free / a first payment (written only by billing.BillingSubscriptionWriter):
--      trial_started_at  — when the trial row was created (NULL = no trial: legacy tenant, or a shop already claimed);
--      trial_ended_at    — when the trial stopped;
--      trial_end_reason  — expired | paid | shop_already_claimed | closed.
-- 2. billing_notices.kind gains 'trial_reminder' (7 / 3 / 1 days before) and 'trial_ended'.
-- 3. billing_keep_runs.trigger gains 'trial_end' (the keep step 7 days after a trial / paid-start move to Free).
-- 4. paid_plans_announcement_state.trial_bar_dismissed_at — the per-user dismiss of the trial bar (V262's writer,
--    billing.PaidPlansAnnouncement, stays the one writer of that table).
-- 5. Domain claims for every existing store of a real merchant (not the demo tenant, not a simulated-courier review
--    tenant, only *.myshopify.com): an older merchant's shop never gets a trial later. A claim is kept forever.
--
-- No trial rows are created here: the backfill for tenants created on/after 27 Nov (Cairo) is an ops endpoint
-- (POST /api/v1/ops/billing/trial-backfill, dry run by default) behind TRACED_BILLING_TRIAL_ENABLED.

-- ---- 1. trial history ---------------------------------------------------------------------------------------------
ALTER TABLE billing_subscriptions
    ADD COLUMN trial_started_at timestamptz,
    ADD COLUMN trial_ended_at   timestamptz,
    ADD COLUMN trial_end_reason text,
    ADD CONSTRAINT billing_subscriptions_trial_end_reason_check
        CHECK (trial_end_reason IN ('expired', 'paid', 'shop_already_claimed', 'closed')),
    ADD CONSTRAINT billing_subscriptions_trial_end_shape
        CHECK ((trial_end_reason IS NULL) = (trial_ended_at IS NULL)),
    -- trial_started_at is not required on a trialing row: a row written before V280 (or by a test fixture) has none.
    ADD CONSTRAINT billing_subscriptions_trialing_not_ended
        CHECK (state <> 'trialing' OR trial_ended_at IS NULL);

-- ---- 2. notices -----------------------------------------------------------------------------------------------------
ALTER TABLE billing_notices DROP CONSTRAINT billing_notices_kind_check;
ALTER TABLE billing_notices ADD CONSTRAINT billing_notices_kind_check
    CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring', 'limit_80', 'limit_100',
                    'downgrade_scheduled', 'cancel_scheduled',
                    'keep_reminder', 'pieces_held', 'plan_restored',
                    'trial_reminder', 'trial_ended'));

-- ---- 3. keep runs ---------------------------------------------------------------------------------------------------
ALTER TABLE billing_keep_runs DROP CONSTRAINT billing_keep_runs_trigger_check;
ALTER TABLE billing_keep_runs ADD CONSTRAINT billing_keep_runs_trigger_check
    CHECK (trigger IN ('scheduled_change', 'cancel', 'past_due_free', 'upgrade', 'trial_end'));

-- ---- 4. trial bar dismiss ---------------------------------------------------------------------------------------------
ALTER TABLE paid_plans_announcement_state ADD COLUMN trial_bar_dismissed_at timestamptz;
GRANT UPDATE (trial_bar_dismissed_at) ON paid_plans_announcement_state TO app_user;

-- ---- 5. claims for existing shops -----------------------------------------------------------------------------------
INSERT INTO billing_trial_claims (shop_domain, tenant_id)
SELECT lower(s.shop_domain), s.tenant_id
  FROM stores s
  JOIN tenants t ON t.id = s.tenant_id
 WHERE NOT t.is_demo
   AND t.id <> '91c6027e-0b23-4c56-84a6-2a769315ed2d'::uuid
   AND NOT EXISTS (SELECT 1 FROM tenant_courier_simulation c WHERE c.tenant_id = s.tenant_id)
   AND lower(s.shop_domain) ~ '^[a-z0-9][a-z0-9-]*\.myshopify\.com$'
ON CONFLICT (shop_domain) DO NOTHING;

COMMENT ON COLUMN billing_subscriptions.trial_end_reason IS
    'Kashier S8 (V280): why the trial stopped — expired | paid | shop_already_claimed | closed. NULL = still in '
    'trial, or never had one.';
