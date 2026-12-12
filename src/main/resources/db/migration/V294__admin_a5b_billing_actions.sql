-- Super admin A5b (2026-12-12) — subscription actions through the A4a action framework.
--
--  1. admin_action_runs: eight BILLING kinds. They are executed in Java (billing's own services, app_user, RLS) — so
--     traced_admin may move a run of an allow-listed billing kind confirmed → executing → done / failed and write its
--     result. sign_out / purge keep the A4a rule exactly: only hatch #20 executes them. Hatch #20 is NOT changed: its
--     preview refuses any kind but sign_out / purge (A4A_WRONG_KIND) before it writes anything, so it never executes a
--     billing kind (AdminBillingActionsGuardTest).
--  2. billing_events.actor_type 'admin' (actor_id = the admin user id, required; details carry admin_run_id).
--  3. billing_periods.status 'complimentary' — an EGP 0 period the renewal job treats as paid (no charge, no receipt).
--  4. billing_subscriptions.cancel_source 'admin'.
--  5. billing_subscriptions.trial_extension_days (0–30, total) / trial_extension_last_days (the latest extension, for
--     "Undo last extension"). BillingLaunch.trialEndsAt includes the stored days — the ONE trial-end function.
--  6. billing_notices kinds 'trial_extended', 'complimentary_period', 'cancel_undone'.

-- ── 1. admin_action_runs ───────────────────────────────────────────────────────────────────────────────────────────
ALTER TABLE admin_action_runs DROP CONSTRAINT admin_action_runs_kind_check;
ALTER TABLE admin_action_runs ADD CONSTRAINT admin_action_runs_kind_check
    CHECK (kind IN ('sign_out', 'purge',
                    'trial_extend', 'trial_extend_undo', 'complimentary_month', 'plan_downgrade',
                    'cancel_at_period_end', 'cancel_undo', 'receipt_copy', 'retry_charge'));

CREATE OR REPLACE FUNCTION admin_action_runs_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    -- The ONLY kinds traced_admin may execute itself (Java, billing services). Never sign_out / purge.
    v_billing constant text[] := ARRAY['trial_extend', 'trial_extend_undo', 'complimentary_month', 'plan_downgrade',
                                       'cancel_at_period_end', 'cancel_undo', 'receipt_copy', 'retry_charge'];
    v_is_billing boolean;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF current_user = 'traced_admin' AND (NEW.status <> 'draft' OR NEW.executed_at IS NOT NULL
                OR NEW.result IS NOT NULL OR NEW.confirmed_at IS NOT NULL) THEN
            RAISE EXCEPTION 'admin_action_runs: a run starts as a draft' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.kind, NEW.tenant_id, NEW.tenant_label, NEW.params, NEW.created_by, NEW.created_at, NEW.dry_run,
        NEW.dry_run_hash) IS DISTINCT FROM
       (OLD.id, OLD.kind, OLD.tenant_id, OLD.tenant_label, OLD.params, OLD.created_by, OLD.created_at, OLD.dry_run,
        OLD.dry_run_hash) THEN
        RAISE EXCEPTION 'admin_action_runs: what a run is never changes' USING ERRCODE = 'check_violation';
    END IF;
    IF current_user = 'traced_admin' THEN
        v_is_billing := OLD.kind = ANY (v_billing);
        IF NEW.status IN ('executing', 'done') AND NEW.status IS DISTINCT FROM OLD.status THEN
            IF NOT v_is_billing THEN
                RAISE EXCEPTION 'admin_action_runs: only the purge hatch executes a run' USING ERRCODE = 'check_violation';
            END IF;
            IF NOT ((OLD.status = 'confirmed' AND NEW.status = 'executing')
                    OR (OLD.status = 'executing' AND NEW.status = 'done')) THEN
                RAISE EXCEPTION 'admin_action_runs: a billing run executes confirmed → executing → done'
                    USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        IF (NEW.executed_at, NEW.result) IS DISTINCT FROM (OLD.executed_at, OLD.result) THEN
            IF NOT v_is_billing THEN
                RAISE EXCEPTION 'admin_action_runs: only the purge hatch records a result' USING ERRCODE = 'check_violation';
            END IF;
            IF NOT (OLD.status = 'executing' AND NEW.status IN ('done', 'failed')) THEN
                RAISE EXCEPTION 'admin_action_runs: a billing result is recorded only when its run ends'
                    USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        IF OLD.status = 'executing' AND NEW.status IS DISTINCT FROM OLD.status AND NOT v_is_billing THEN
            RAISE EXCEPTION 'admin_action_runs: only the purge hatch ends an executing run' USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.status IN ('done', 'failed', 'cancelled', 'expired') AND NEW.status IS DISTINCT FROM OLD.status THEN
            RAISE EXCEPTION 'admin_action_runs: an ended run stays ended' USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status = 'confirmed' AND OLD.status <> 'confirmed' AND OLD.status <> 'draft' THEN
            RAISE EXCEPTION 'admin_action_runs: only a draft is confirmed' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END $$;

-- ── 2. billing_events: the admin actor ─────────────────────────────────────────────────────────────────────────────
ALTER TABLE billing_events DROP CONSTRAINT billing_events_actor_type_check;
ALTER TABLE billing_events ADD CONSTRAINT billing_events_actor_type_check
    CHECK (actor_type IN ('user', 'system', 'ops', 'admin'));
ALTER TABLE billing_events ADD CONSTRAINT billing_events_admin_actor
    CHECK (actor_type <> 'admin' OR (actor_id IS NOT NULL AND details ? 'admin_run_id'));
CREATE INDEX billing_events_admin_run_idx ON billing_events (tenant_id, (details ->> 'admin_run_id'))
    WHERE actor_type = 'admin';

-- ── 3. billing_periods: complimentary ──────────────────────────────────────────────────────────────────────────────
ALTER TABLE billing_periods DROP CONSTRAINT billing_periods_status_check;
ALTER TABLE billing_periods ADD CONSTRAINT billing_periods_status_check
    CHECK (status IN ('open', 'paid', 'unpaid', 'void', 'complimentary'));
ALTER TABLE billing_periods ADD CONSTRAINT billing_periods_complimentary_free
    CHECK (status <> 'complimentary' OR amount_minor = 0);

-- ── 4. billing_subscriptions.cancel_source 'admin' ─────────────────────────────────────────────────────────────────
ALTER TABLE billing_subscriptions DROP CONSTRAINT billing_subscriptions_cancel_source_check;
ALTER TABLE billing_subscriptions ADD CONSTRAINT billing_subscriptions_cancel_source_check
    CHECK (cancel_source IN ('owner', 'shopify_uninstall', 'admin'));

-- ── 5. trial extensions ────────────────────────────────────────────────────────────────────────────────────────────
ALTER TABLE billing_subscriptions
    ADD COLUMN trial_extension_days      integer NOT NULL DEFAULT 0
        CHECK (trial_extension_days BETWEEN 0 AND 30),
    ADD COLUMN trial_extension_last_days integer
        CHECK (trial_extension_last_days IS NULL OR trial_extension_last_days BETWEEN 1 AND 30);
ALTER TABLE billing_subscriptions ADD CONSTRAINT billing_subscriptions_trial_extension_last
    CHECK (trial_extension_last_days IS NULL OR trial_extension_last_days <= trial_extension_days);

-- ── 6. billing_notices kinds ───────────────────────────────────────────────────────────────────────────────────────
ALTER TABLE billing_notices DROP CONSTRAINT billing_notices_kind_check;
ALTER TABLE billing_notices ADD CONSTRAINT billing_notices_kind_check
    CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring', 'limit_80', 'limit_100',
                    'downgrade_scheduled', 'cancel_scheduled',
                    'keep_reminder', 'pieces_held', 'plan_restored',
                    'trial_reminder', 'trial_ended', 'owner_reminder',
                    'trial_extended', 'complimentary_period', 'cancel_undone'));

COMMENT ON COLUMN billing_subscriptions.trial_extension_days IS
    'A5b: days an admin added to this trial (total, ≤ 30). BillingLaunch.trialEndsAt includes them.';
COMMENT ON COLUMN billing_subscriptions.trial_extension_last_days IS
    'A5b: the latest extension (for "Undo last extension"); NULL once undone.';
