-- Free plan gate (TRACED_BILLING_FREE_GATE_ENABLED, 2026-12-10).
--
-- 1. billing_free_gates — one row per tenant: the gate of the tenant's CURRENT stay on Free (free_since =
--    billing_subscriptions.downgraded_at, or the paid-start deadline for a row-less tenant). A new move to Free
--    (another free_since) starts the row again. hide_at = free_since + TRACED_BILLING_FREE_HIDE_DELAY_DAYS: the
--    moment Shopify stock goes down by the held pieces; default_at = max(hide_at, the moment the gate first opened
--    + the same delay) — when a never-confirmed gate applies the default. Written only by billing.freegate.FreeGates.
-- 2. The owner's piece choice (shared by the gate's step 3 and Settings › Billing's keep picker), per tenant:
--    billing_keep_piece_choices (kept location + method), billing_keep_choice_variants (whole variants ticked),
--    billing_keep_choice_scans (pieces scanned to keep / to put aside). Written only by billing.freegate.KeepPieces.
-- 3. billing_keep_runs.trigger gains 'free_gate' (holds applied by the gate: confirm, default, re-apply).
-- 4. billing_notices.kind gains 'owner_reminder' (a manager / worker asked the owner to pay; key = the hour).

CREATE TABLE billing_free_gates (
    tenant_id          uuid        PRIMARY KEY REFERENCES tenants(id),
    free_since         timestamptz NOT NULL,
    opened_at          timestamptz NOT NULL DEFAULT now(),
    hide_at            timestamptz NOT NULL,
    default_at         timestamptz NOT NULL,
    state              text        NOT NULL CHECK (state IN ('open', 'confirmed', 'defaulted', 'cleared')),
    step               smallint    NOT NULL DEFAULT 1 CHECK (step BETWEEN 1 AND 4),
    kept_location_id   uuid,
    confirmed_at       timestamptz,
    confirmed_by       uuid,
    shopify_applied_at timestamptz,
    cleared_at         timestamptz,
    cleared_reason     text CHECK (cleared_reason IN ('paid', 'within_limits')),
    last_reminded_at   timestamptz,
    updated_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_free_gates_kept_location_fk FOREIGN KEY (kept_location_id, tenant_id)
        REFERENCES locations (id, tenant_id),
    CONSTRAINT billing_free_gates_confirmed_shape CHECK (state <> 'confirmed' OR confirmed_at IS NOT NULL),
    CONSTRAINT billing_free_gates_cleared_shape CHECK ((state = 'cleared') = (cleared_at IS NOT NULL)),
    CONSTRAINT billing_free_gates_default_after_hide CHECK (default_at >= hide_at)
);
CREATE INDEX billing_free_gates_due_idx ON billing_free_gates (hide_at) WHERE shopify_applied_at IS NULL;

CREATE TABLE billing_keep_piece_choices (
    tenant_id    uuid        PRIMARY KEY REFERENCES tenants(id),
    location_id  uuid,
    method       text        NOT NULL DEFAULT 'variants' CHECK (method IN ('variants', 'keep', 'aside')),
    updated_by   uuid,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_keep_piece_choices_location_fk FOREIGN KEY (location_id, tenant_id)
        REFERENCES locations (id, tenant_id)
);

CREATE TABLE billing_keep_choice_variants (
    tenant_id   uuid        NOT NULL REFERENCES tenants(id),
    variant_id  uuid        NOT NULL REFERENCES variants(id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, variant_id)
);

CREATE TABLE billing_keep_choice_scans (
    tenant_id   uuid        NOT NULL REFERENCES tenants(id),
    piece_id    text        NOT NULL REFERENCES pieces(id),
    choice      text        NOT NULL CHECK (choice IN ('keep', 'aside')),
    variant_id  uuid        NOT NULL REFERENCES variants(id),
    scanned_by  uuid,
    scanned_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, piece_id)
);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['billing_free_gates', 'billing_keep_piece_choices', 'billing_keep_choice_variants',
                             'billing_keep_choice_scans'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I '
                    || 'USING (tenant_id = NULLIF(current_setting(''app.current_tenant'', true), '''')::uuid) '
                    || 'WITH CHECK (tenant_id = NULLIF(current_setting(''app.current_tenant'', true), '''')::uuid)', t);
        EXECUTE format('REVOKE ALL ON %I FROM PUBLIC', t);
        EXECUTE format('REVOKE ALL ON %I FROM app_user', t);
    END LOOP;
END $$;

GRANT SELECT, INSERT, UPDATE ON billing_free_gates TO app_user;
GRANT SELECT, INSERT, UPDATE ON billing_keep_piece_choices TO app_user;
GRANT SELECT, INSERT, DELETE ON billing_keep_choice_variants TO app_user;
GRANT SELECT, INSERT, UPDATE, DELETE ON billing_keep_choice_scans TO app_user;

ALTER TABLE billing_keep_runs DROP CONSTRAINT billing_keep_runs_trigger_check;
ALTER TABLE billing_keep_runs ADD CONSTRAINT billing_keep_runs_trigger_check
    CHECK (trigger IN ('scheduled_change', 'cancel', 'past_due_free', 'upgrade', 'trial_end', 'free_gate'));

ALTER TABLE billing_notices DROP CONSTRAINT billing_notices_kind_check;
ALTER TABLE billing_notices ADD CONSTRAINT billing_notices_kind_check
    CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring', 'limit_80', 'limit_100',
                    'downgrade_scheduled', 'cancel_scheduled',
                    'keep_reminder', 'pieces_held', 'plan_restored',
                    'trial_reminder', 'trial_ended', 'owner_reminder'));

COMMENT ON TABLE billing_free_gates IS
    'Free plan gate (2026-12-10): one row per tenant for its current stay on Free. Written only by FreeGates.';
COMMENT ON TABLE billing_keep_choice_scans IS
    'The owner''s keep picker: pieces scanned to keep / put aside. Written only by KeepPieces.';
