-- ============================================================
-- V258 — Kashier billing S4: the first payment (checkout → Kashier hosted page → activation).
--
-- billing_charge_attempts:
--   * a 'first' attempt stands alone (no period yet): the subscription and its first PAID period are created
--     together at activation, never at checkout — an abandoned checkout leaves no empty period behind;
--   * it carries what is being bought (plan_code / interval / plan_version → billing_plans) and its Kashier hosted
--     session (id, URL, expiry) — the URL is not a secret (an https page on kashier.io), never a token;
--   * last_failure_code: Kashier's code of the latest declined try on the hosted page (the page allows 3 tries,
--     so a FAILURE does not end the attempt);
--   * status 'expired': the hosted session ran out unpaid;
--   * at most ONE in-flight 'first' attempt per tenant.
--
-- billing_subscriptions.mode (test | live): the Kashier mode of the card a renewal would charge. Required for every
-- row that can be renewed (active / past_due); a trial or free row has no card, so no mode. S5 renews only rows
-- whose mode equals the running KashierMode — a test card is never charged with live keys.
-- (billing_charge_attempts.mode already exists, NOT NULL, since V251.)
-- ============================================================

ALTER TABLE billing_subscriptions
    ADD COLUMN mode text CHECK (mode IN ('test', 'live')),
    ADD CONSTRAINT billing_subscriptions_mode_shape CHECK (state IN ('trialing', 'free') OR mode IS NOT NULL);

ALTER TABLE billing_charge_attempts
    ADD COLUMN plan_code          text,
    ADD COLUMN interval           text,
    ADD COLUMN plan_version       integer,
    ADD COLUMN kashier_session_id text CHECK (char_length(kashier_session_id) BETWEEN 1 AND 128),
    ADD COLUMN session_url        text CHECK (char_length(session_url) BETWEEN 1 AND 500 AND session_url LIKE 'https://%'),
    ADD COLUMN session_expires_at timestamptz,
    ADD COLUMN last_failure_code  text CHECK (char_length(last_failure_code) BETWEEN 1 AND 40),
    ADD COLUMN created_by         uuid,
    ADD CONSTRAINT billing_charge_attempts_plan_fk FOREIGN KEY (plan_code, interval, plan_version)
        REFERENCES billing_plans (code, interval, version),
    ADD CONSTRAINT billing_charge_attempts_first_shape CHECK (
        kind <> 'first' OR (plan_code IS NOT NULL AND interval IS NOT NULL AND plan_version IS NOT NULL)),
    ADD CONSTRAINT billing_charge_attempts_session_shape CHECK (
        (kashier_session_id IS NULL) = (session_url IS NULL)
        AND (kashier_session_id IS NULL) = (session_expires_at IS NULL));

-- 'expired' joins the statuses.
ALTER TABLE billing_charge_attempts DROP CONSTRAINT billing_charge_attempts_status_check;
ALTER TABLE billing_charge_attempts ADD CONSTRAINT billing_charge_attempts_status_check CHECK (status IN
    ('queued', 'pending', 'succeeded', 'declined', 'failed', 'failed_ambiguous', 'needs_review', 'expired'));

-- first / renewal paid a period; now only renewal must name one up front (first gets its period at activation).
ALTER TABLE billing_charge_attempts DROP CONSTRAINT billing_charge_attempts_period_shape;
ALTER TABLE billing_charge_attempts ADD CONSTRAINT billing_charge_attempts_period_shape CHECK (
    kind IN ('first', 'proration', 'card_verify') OR period_id IS NOT NULL);

CREATE UNIQUE INDEX billing_charge_attempts_one_first_in_flight
    ON billing_charge_attempts (tenant_id)
    WHERE kind = 'first' AND status IN ('pending', 'failed_ambiguous', 'needs_review');

-- The attempt sweeper's scan (pending first attempts).
CREATE INDEX billing_charge_attempts_pending_first_idx
    ON billing_charge_attempts (created_at) WHERE kind = 'first' AND status = 'pending';
