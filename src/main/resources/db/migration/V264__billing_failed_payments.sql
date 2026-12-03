-- Kashier billing S6a — failed payments: Pay now (saved card / another card), the 03:00 move to Free, owner notices,
-- chargebacks. Schema only; every switch that uses it defaults off / dry run.
--
-- 1. billing_charge_attempts
--    - kind 'recovery': "Use another card" — a hosted Kashier session that pays the declined renewal period of a
--      past_due subscription and saves the new card (settled by BillingActivationService, like a first payment).
--      The saved-card retry ("Pay now") stays kind 'renewal' (created_by = the owner who clicked).
--    - charged_back_at / chargeback_resolved_at / chargeback_resolved_by_ops: a chargeback recorded by ops on a
--      succeeded charge. The attempt keeps status 'succeeded' (the charge did happen); the open ops review is
--      charged_back_at set AND chargeback_resolved_at NULL — a separate flag, never 'needs_review'.
-- 2. billing_subscriptions.downgraded_at — when the 03:00 job moved a past_due subscription to Free.
-- 3. billing_payment_methods — the old card's token is deleted at Kashier after "Use another card" replaced it:
--    kashier_delete_requested_at (set when the card is soft-deleted by a recovery), kashier_token_deleted_at,
--    kashier_delete_attempts, kashier_delete_error (an error CODE / class only). The delete never blocks the recovery.
-- 4. billing_notices — owner emails (payment failed, moved to Free, card expiring), at most once each:
--    UNIQUE (tenant_id, kind, notice_key). Send state like receipts: queued → sending (claimed, committed) → sent |
--    failed (definite, re-sent by the sweep ≤ 5 times) | unknown (stuck in 'sending' — never re-sent, ops alerted).
--    payload: amounts, plan code, card last 4, downgrade instant, expiry month — never a token, key or Kashier body.
--    RLS NULLIF; app_user SELECT, INSERT, UPDATE of the send columns only; no DELETE / TRUNCATE.

-- ---- 1. attempts ---------------------------------------------------------------------------------------------
ALTER TABLE billing_charge_attempts DROP CONSTRAINT billing_charge_attempts_kind_check;
ALTER TABLE billing_charge_attempts ADD CONSTRAINT billing_charge_attempts_kind_check
    CHECK (kind IN ('first', 'renewal', 'recovery', 'proration', 'card_verify'));

-- A recovery always pays a named period and names its plan (the subscription's own version).
ALTER TABLE billing_charge_attempts ADD CONSTRAINT billing_charge_attempts_recovery_shape CHECK (
    kind <> 'recovery' OR (period_id IS NOT NULL AND plan_code IS NOT NULL AND interval IS NOT NULL
                           AND plan_version IS NOT NULL));

ALTER TABLE billing_charge_attempts
    ADD COLUMN charged_back_at            timestamptz,
    ADD COLUMN chargeback_resolved_at     timestamptz,
    ADD CONSTRAINT billing_charge_attempts_chargeback_shape CHECK (
        (charged_back_at IS NULL OR status = 'succeeded')
        AND (chargeback_resolved_at IS NULL OR charged_back_at IS NOT NULL));

-- The attempt sweeper's scan now covers pending recovery sessions too.
CREATE INDEX billing_charge_attempts_pending_recovery_idx
    ON billing_charge_attempts (created_at) WHERE kind = 'recovery' AND status = 'pending';

-- ---- 2. subscriptions ----------------------------------------------------------------------------------------
ALTER TABLE billing_subscriptions ADD COLUMN downgraded_at timestamptz;

-- ---- 3. payment methods --------------------------------------------------------------------------------------
ALTER TABLE billing_payment_methods
    ADD COLUMN kashier_delete_requested_at timestamptz,
    ADD COLUMN kashier_token_deleted_at    timestamptz,
    ADD COLUMN kashier_delete_attempts     integer NOT NULL DEFAULT 0 CHECK (kashier_delete_attempts >= 0),
    ADD COLUMN kashier_delete_error        text CHECK (char_length(kashier_delete_error) <= 100),
    ADD CONSTRAINT billing_payment_methods_kashier_delete_shape CHECK (
        (kashier_delete_requested_at IS NULL OR status = 'deleted')
        AND (kashier_token_deleted_at IS NULL OR kashier_delete_requested_at IS NOT NULL));

CREATE INDEX billing_payment_methods_kashier_delete_idx
    ON billing_payment_methods (kashier_delete_requested_at)
    WHERE kashier_delete_requested_at IS NOT NULL AND kashier_token_deleted_at IS NULL;

-- ---- 4. notices ----------------------------------------------------------------------------------------------
CREATE TABLE billing_notices (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid        NOT NULL REFERENCES tenants(id),
    kind            text        NOT NULL CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring')),
    notice_key      text        NOT NULL CHECK (char_length(notice_key) BETWEEN 1 AND 200),
    mode            text        NOT NULL CHECK (mode IN ('test', 'live')),
    payload         jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(payload) = 'object'),
    send_status     text        NOT NULL DEFAULT 'queued'
                                CHECK (send_status IN ('queued', 'sending', 'sent', 'failed', 'unknown')),
    send_attempts   integer     NOT NULL DEFAULT 0 CHECK (send_attempts >= 0),
    send_started_at timestamptz,
    sent_at         timestamptz,
    recipients      integer     CHECK (recipients >= 0),
    last_send_error text        CHECK (char_length(last_send_error) <= 100),
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_notices_key UNIQUE (tenant_id, kind, notice_key)
);
CREATE INDEX billing_notices_unsent_idx ON billing_notices (created_at)
    WHERE send_status IN ('queued', 'failed', 'sending');

ALTER TABLE billing_notices ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_notices FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON billing_notices
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

REVOKE ALL ON billing_notices FROM PUBLIC;
REVOKE ALL ON billing_notices FROM app_user;
GRANT SELECT, INSERT ON billing_notices TO app_user;
GRANT UPDATE (send_status, send_attempts, send_started_at, sent_at, recipients, last_send_error)
    ON billing_notices TO app_user;
