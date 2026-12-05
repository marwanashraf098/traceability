-- Kashier S7b — "choose what to keep", plan hold, Shopify hold / release (2026-12-05; S7 Step 0 decisions Q5–Q8, Q11).
--
-- When a store moves to a plan with lower limits (a scheduled downgrade at its period end, a cancel at its period end,
-- or — 7 days after — a failed-payment move to Free), Traced keeps what the owner chose (or the default rule) and puts
-- the rest aside: users deactivated (reason 'plan'), locations archived (reason 'plan', pieces left in place), sellable
-- pieces 'plan_held'. An upgrade restores them up to the new limits. Hand-deactivated users / hand-archived locations are
-- never touched.
--
-- 1. piece_status 'plan_held'. Nothing below names it: ALTER TYPE … ADD VALUE can't be referenced in the transaction that
--    adds it (V65 / V80 / V88 precedent). Only 'available' pieces become plan_held (InventoryLedger: available ↔
--    plan_held, plan_held → lost through a stock take). NOT counted toward the plan's piece limit
--    (PieceStatus.NOT_COUNTED_TOWARD_LIMIT).
-- 2. users.deactivated_reason ('plan' | NULL = by hand / before V279) and locations.archive_reason ('plan' | NULL).
--    locations.created_at (locations had no timestamp): a location added AFTER the owner's choice goes by the default
--    rule. Existing rows get the migration's time — before any choice. now() is STABLE → no table rewrite.
-- 3. billing_keep_selections — the owner's choice for ONE boundary (users / locations by id, pieces as "keep N of
--    variant X"); re-validated at the boundary, a choice made for another boundary is ignored.
-- 4. billing_keep_runs — one row per boundary the keep step ran for (or, for a failed-payment Free move, will run for:
--    'pending' until due_at = the move + 7 days), and one per restore after an upgrade. Counts only, no PII.
-- 5. plan_hold_shopify_syncs — ONE claim per keep run for its Shopify decrement (pushPlanHold, the tenth named
--    decrement, Traced Main location only): 'queued' → 'pending' → 'pushed' | 'failed' (definite, re-sent ≤ 5) |
--    'failed_ambiguous' (never re-sent) | 'skipped' + reason. Exactly the transfer_shopify_syncs shape (V157).
-- 6. shopify_inventory_adjustments.trigger_type gains 'plan_release' (+1 when a held piece is released, only when its
--    hold reached Shopify) — the existing increment path.
-- 7. billing_notices.kind gains 'keep_reminder', 'pieces_held', 'plan_restored'.
--
-- Every new table: RLS ENABLE + FORCE, NULLIF tenant policy, explicit REVOKEs (no DELETE / TRUNCATE for app_user).

-- ---- 1. piece status ----------------------------------------------------------------------------------------------
ALTER TYPE piece_status ADD VALUE IF NOT EXISTS 'plan_held';

-- ---- 2. users / locations ------------------------------------------------------------------------------------------
ALTER TABLE users
    ADD COLUMN deactivated_reason text,
    ADD CONSTRAINT users_deactivated_reason_check CHECK (deactivated_reason IN ('plan')),
    ADD CONSTRAINT users_deactivated_reason_shape CHECK (deactivated_reason IS NULL OR NOT active);

ALTER TABLE locations
    ADD COLUMN created_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN archive_reason text,
    ADD CONSTRAINT locations_archive_reason_check CHECK (archive_reason IN ('plan')),
    ADD CONSTRAINT locations_archive_reason_shape CHECK (archive_reason IS NULL OR archived_at IS NOT NULL);

COMMENT ON COLUMN users.deactivated_reason IS
    'S7b: ''plan'' = deactivated by the keep step (an upgrade may reactivate it); NULL = by hand (never touched by billing).';
COMMENT ON COLUMN locations.archive_reason IS
    'S7b: ''plan'' = archived by the keep step (an upgrade may un-archive it); NULL = by hand (never touched by billing).';

-- ---- 3. billing_keep_selections ------------------------------------------------------------------------------------
CREATE TABLE billing_keep_selections (
    tenant_id     uuid        PRIMARY KEY REFERENCES tenants(id),
    boundary_key  text        NOT NULL CHECK (char_length(boundary_key) BETWEEN 1 AND 120),
    user_ids      uuid[]      NOT NULL DEFAULT '{}',
    location_ids  uuid[]      NOT NULL DEFAULT '{}',
    pieces        jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(pieces) = 'object'),
    chosen_by     uuid        NOT NULL,
    chosen_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_keep_selections_chosen_by_fk FOREIGN KEY (chosen_by, tenant_id) REFERENCES users (id, tenant_id)
);

ALTER TABLE billing_keep_selections ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_keep_selections FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON billing_keep_selections
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
REVOKE ALL ON billing_keep_selections FROM PUBLIC;
REVOKE ALL ON billing_keep_selections FROM app_user;
GRANT SELECT, INSERT, UPDATE ON billing_keep_selections TO app_user;

-- ---- 4. billing_keep_runs ------------------------------------------------------------------------------------------
CREATE TABLE billing_keep_runs (
    id                   uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id            uuid        NOT NULL REFERENCES tenants(id),
    trigger              text        NOT NULL
        CHECK (trigger IN ('scheduled_change', 'cancel', 'past_due_free', 'upgrade')),
    boundary_key         text        NOT NULL CHECK (char_length(boundary_key) BETWEEN 1 AND 120),
    due_at               timestamptz NOT NULL,
    plan_code            text        NOT NULL,
    plan_interval        text        NOT NULL CHECK (plan_interval IN ('month', 'year')),
    plan_version         integer     NOT NULL,
    status               text        NOT NULL CHECK (status IN ('pending', 'applied', 'dry_run', 'cancelled')),
    held_pieces          integer     NOT NULL DEFAULT 0 CHECK (held_pieces >= 0),
    deactivated_users    integer     NOT NULL DEFAULT 0 CHECK (deactivated_users >= 0),
    archived_locations   integer     NOT NULL DEFAULT 0 CHECK (archived_locations >= 0),
    released_pieces      integer     NOT NULL DEFAULT 0 CHECK (released_pieces >= 0),
    reactivated_users    integer     NOT NULL DEFAULT 0 CHECK (reactivated_users >= 0),
    unarchived_locations integer     NOT NULL DEFAULT 0 CHECK (unarchived_locations >= 0),
    details              jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(details) = 'object'),
    created_at           timestamptz NOT NULL DEFAULT now(),
    applied_at           timestamptz,
    CONSTRAINT billing_keep_runs_boundary UNIQUE (tenant_id, boundary_key),
    CONSTRAINT billing_keep_runs_id_tenant UNIQUE (id, tenant_id),
    CONSTRAINT billing_keep_runs_applied_shape CHECK (status NOT IN ('applied', 'dry_run') OR applied_at IS NOT NULL)
);
CREATE INDEX billing_keep_runs_pending_idx ON billing_keep_runs (due_at) WHERE status = 'pending';

ALTER TABLE billing_keep_runs ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_keep_runs FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON billing_keep_runs
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
REVOKE ALL ON billing_keep_runs FROM PUBLIC;
REVOKE ALL ON billing_keep_runs FROM app_user;
GRANT SELECT, INSERT ON billing_keep_runs TO app_user;
GRANT UPDATE (status, held_pieces, deactivated_users, archived_locations, released_pieces, reactivated_users,
              unarchived_locations, details, applied_at) ON billing_keep_runs TO app_user;

-- ---- 5. plan_hold_shopify_syncs ------------------------------------------------------------------------------------
CREATE TABLE plan_hold_shopify_syncs (
    id               uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid        NOT NULL REFERENCES tenants(id),
    keep_run_id      uuid        NOT NULL,
    location_id      uuid        REFERENCES locations(id),
    status           text        NOT NULL
        CHECK (status IN ('queued', 'pending', 'pushed', 'failed', 'failed_ambiguous', 'skipped')),
    reason           text,
    deltas           jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(deltas) = 'object'),
    piece_ids        jsonb       NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(piece_ids) = 'array'),
    payload          jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(payload) = 'object'),
    attempt_count    integer     NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    error            text,
    created_at       timestamptz NOT NULL DEFAULT now(),
    send_started_at  timestamptz,
    pushed_at        timestamptz,
    CHECK (status <> 'skipped' OR reason IS NOT NULL),
    CONSTRAINT plan_hold_shopify_syncs_one_per_run UNIQUE (keep_run_id),
    CONSTRAINT plan_hold_shopify_syncs_run_fk FOREIGN KEY (keep_run_id, tenant_id)
        REFERENCES billing_keep_runs (id, tenant_id)
);
CREATE INDEX ix_plan_hold_shopify_syncs_open
    ON plan_hold_shopify_syncs (tenant_id, status, created_at)
    WHERE status IN ('queued', 'pending', 'failed', 'failed_ambiguous');

ALTER TABLE plan_hold_shopify_syncs ENABLE ROW LEVEL SECURITY;
ALTER TABLE plan_hold_shopify_syncs FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON plan_hold_shopify_syncs
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
-- A claim is a record of what was (or wasn't) sent: app_user never deletes one.
REVOKE ALL ON plan_hold_shopify_syncs FROM PUBLIC;
REVOKE ALL ON plan_hold_shopify_syncs FROM app_user;
GRANT SELECT, INSERT ON plan_hold_shopify_syncs TO app_user;
GRANT UPDATE (status, reason, error, attempt_count, send_started_at, pushed_at) ON plan_hold_shopify_syncs TO app_user;

-- ---- 6. increment trigger 'plan_release' ---------------------------------------------------------------------------
ALTER TABLE shopify_inventory_adjustments DROP CONSTRAINT shopify_inventory_adjustments_trigger_type_check;
ALTER TABLE shopify_inventory_adjustments ADD CONSTRAINT shopify_inventory_adjustments_trigger_type_check
    CHECK (trigger_type IN ('receiving_session', 'return_inspection', 'damage_move', 'initial_seed',
                            'void_correction', 'hold_enter', 'hold_exit', 'exchange_dispatch',
                            'stock_take_found', 'transfer_return',
                            'piece_write_off', 'piece_write_off_return', 'damage_restore',
                            'damaged_restore_increment',
                            'piece_sold', 'piece_sold_return',
                            'plan_release'));

-- ---- 7. notices -----------------------------------------------------------------------------------------------------
ALTER TABLE billing_notices DROP CONSTRAINT billing_notices_kind_check;
ALTER TABLE billing_notices ADD CONSTRAINT billing_notices_kind_check
    CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring', 'limit_80', 'limit_100',
                    'downgrade_scheduled', 'cancel_scheduled',
                    'keep_reminder', 'pieces_held', 'plan_restored'));
