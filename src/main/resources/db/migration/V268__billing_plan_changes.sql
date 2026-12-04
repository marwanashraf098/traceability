-- ============================================================
-- V268 — Kashier billing S7a: plan changes (approved 2026-12-03).
--   * Immediate upgrade with proration: a 'proration' charge attempt stands alone (no period while the plan changes
--     inside the current period; a monthly → yearly upgrade gets its new yearly period on success). It records the
--     subscription, the plan it leaves, the span it pays for and the day counts, so the settle, the receipt and ops
--     can explain it without recomputing anything.
--   * Scheduled downgrade / interval change (applied at the renewal boundary, price FROZEN at the version the owner
--     saw) and cancel at period end (existing cancel_at_period_end) — who asked, when, and why (owner / Shopify
--     uninstall).
--   * Receipts of kind 'proration'; two notice kinds (downgrade scheduled, cancel scheduled).
--   * refresh_tokens.revoked_reason 'user_deactivated' (every user deactivation revokes the user's refresh tokens).
-- Nothing here changes a row; every new column is NULL for existing rows.
-- ============================================================

-- ---- 1. billing_charge_attempts: the proration columns --------------------------------------------------------
ALTER TABLE billing_charge_attempts
    ADD COLUMN subscription_id      uuid,
    ADD COLUMN from_plan_code       text,
    ADD COLUMN from_interval        text,
    ADD COLUMN from_plan_version    integer,
    ADD COLUMN from_period_end      timestamptz,
    ADD COLUMN covers_from          timestamptz,
    ADD COLUMN covers_to            timestamptz,
    ADD COLUMN days_left            integer CHECK (days_left >= 0),
    ADD COLUMN days_total           integer CHECK (days_total >= 1),
    ADD COLUMN credit_minor         bigint  CHECK (credit_minor >= 0),
    ADD CONSTRAINT billing_charge_attempts_subscription_fk FOREIGN KEY (subscription_id, tenant_id)
        REFERENCES billing_subscriptions (id, tenant_id),
    ADD CONSTRAINT billing_charge_attempts_from_plan_fk FOREIGN KEY (from_plan_code, from_interval, from_plan_version)
        REFERENCES billing_plans (code, interval, version),
    ADD CONSTRAINT billing_charge_attempts_proration_shape CHECK (
        kind <> 'proration' OR (
            subscription_id IS NOT NULL AND plan_code IS NOT NULL AND interval IS NOT NULL AND plan_version IS NOT NULL
            AND from_plan_code IS NOT NULL AND from_interval IS NOT NULL AND from_plan_version IS NOT NULL
            AND from_period_end IS NOT NULL AND covers_from IS NOT NULL AND covers_to IS NOT NULL AND covers_to > covers_from
            AND days_left IS NOT NULL AND days_total IS NOT NULL));

-- One proration in flight per tenant (the per-period index can't see a proration: it has no period while in flight).
CREATE UNIQUE INDEX billing_charge_attempts_one_proration_in_flight
    ON billing_charge_attempts (tenant_id)
    WHERE kind = 'proration' AND status IN ('pending', 'failed_ambiguous', 'needs_review');

CREATE INDEX billing_charge_attempts_proration_open_idx
    ON billing_charge_attempts (created_at)
    WHERE kind = 'proration' AND status IN ('pending', 'failed_ambiguous');

-- ---- 2. billing_subscriptions: the scheduled change --------------------------------------------------------------
ALTER TABLE billing_subscriptions
    ADD COLUMN scheduled_plan_version integer,
    ADD COLUMN scheduled_at           timestamptz,
    ADD COLUMN scheduled_by           uuid,
    ADD COLUMN cancel_requested_at    timestamptz,
    ADD COLUMN cancel_requested_by    uuid,
    ADD COLUMN cancel_source          text CHECK (cancel_source IN ('owner', 'shopify_uninstall')),
    ADD CONSTRAINT billing_subscriptions_scheduled_plan_fk
        FOREIGN KEY (scheduled_plan_code, scheduled_interval, scheduled_plan_version)
        REFERENCES billing_plans (code, interval, version),
    -- a schedule names its frozen version; a cancel and a plan schedule never coexist.
    ADD CONSTRAINT billing_subscriptions_scheduled_version_shape CHECK (
        (scheduled_plan_code IS NULL) = (scheduled_plan_version IS NULL)
        AND (scheduled_plan_code IS NULL OR scheduled_at IS NOT NULL)),
    ADD CONSTRAINT billing_subscriptions_cancel_or_schedule CHECK (
        NOT (cancel_at_period_end AND scheduled_plan_code IS NOT NULL)),
    ADD CONSTRAINT billing_subscriptions_cancel_shape CHECK (
        NOT cancel_at_period_end OR (cancel_requested_at IS NOT NULL AND cancel_source IS NOT NULL));

-- ---- 3. receipts: kind 'proration' -------------------------------------------------------------------------------
ALTER TABLE billing_receipts DROP CONSTRAINT billing_receipts_kind_check;
ALTER TABLE billing_receipts ADD CONSTRAINT billing_receipts_kind_check
    CHECK (kind IN ('first', 'renewal', 'proration'));

-- ---- 4. notices: downgrade / cancel scheduled ------------------------------------------------------------------
ALTER TABLE billing_notices DROP CONSTRAINT billing_notices_kind_check;
ALTER TABLE billing_notices ADD CONSTRAINT billing_notices_kind_check
    CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring', 'limit_80', 'limit_100',
                    'downgrade_scheduled', 'cancel_scheduled'));

-- ---- 5. refresh tokens: revoked because the user was deactivated ------------------------------------------------
ALTER TABLE refresh_tokens DROP CONSTRAINT refresh_tokens_revoked_reason_check;
ALTER TABLE refresh_tokens ADD CONSTRAINT refresh_tokens_revoked_reason_check
    CHECK (revoked_reason IN ('logout_device', 'logout_all', 'password_reset', 'rotated', 'pin_switch',
                              'orphan_cleanup', 'user_deactivated'));

COMMENT ON COLUMN billing_subscriptions.scheduled_plan_version IS
    'S7a: the plan version a scheduled downgrade / interval change renews at — frozen when the owner scheduled it.';
COMMENT ON COLUMN billing_charge_attempts.covers_from IS
    'S7a proration: the span [covers_from, covers_to) the charge pays for (claim time → the period end, or the new yearly period).';
