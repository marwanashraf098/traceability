-- Kashier S6b — plan limits (2026-12-03).
--
-- 1. locations.archived_at / archived_by — "Archive location" (Settings › Locations). Allowed only for a location with
--    no counted pieces (PieceStatus.COUNTS_TOWARD_LIMIT), never the main warehouse or the default location. An archived
--    location is not counted toward the plan's location limit, is left out of GET /locations (unless asked) and can't
--    receive stock (receiving, transfers, a bazar). Nothing is deleted.
-- 2. billing_notices.kind gains 'limit_80' / 'limit_100' — the owners' "close to / reached your plan limit" emails,
--    still at most once per (tenant, kind, notice_key); the key carries the dimension + its crossing number.
-- 3. billing_limit_states — per tenant + dimension (pieces | users | locations): the highest notice level already sent
--    in the current crossing (0 | 80 | 100) and the crossing number (epoch). The daily usage sweep is its ONLY writer:
--    a level is sent once; it re-arms (level 0, epoch + 1) only after usage falls below 70 %.
--    RLS NULLIF; app_user SELECT / INSERT / UPDATE (level, epoch, updated_at); no DELETE / TRUNCATE.

-- ---- 1. locations -----------------------------------------------------------------------------------------------
ALTER TABLE locations
    ADD COLUMN archived_at timestamptz,
    ADD COLUMN archived_by uuid,
    ADD CONSTRAINT locations_archived_shape CHECK (archived_by IS NULL OR archived_at IS NOT NULL),
    ADD CONSTRAINT locations_archived_not_main CHECK (archived_at IS NULL OR (NOT is_fulfillment AND NOT is_default));

-- ---- 2. billing_notices -----------------------------------------------------------------------------------------
ALTER TABLE billing_notices DROP CONSTRAINT billing_notices_kind_check;
ALTER TABLE billing_notices ADD CONSTRAINT billing_notices_kind_check
    CHECK (kind IN ('payment_failed', 'downgraded', 'card_expiring', 'limit_80', 'limit_100'));

-- ---- 3. billing_limit_states ------------------------------------------------------------------------------------
CREATE TABLE billing_limit_states (
    tenant_id   uuid        NOT NULL REFERENCES tenants(id),
    dimension   text        NOT NULL CHECK (dimension IN ('pieces', 'users', 'locations')),
    level       smallint    NOT NULL DEFAULT 0 CHECK (level IN (0, 80, 100)),
    epoch       integer     NOT NULL DEFAULT 1 CHECK (epoch >= 1),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, dimension)
);

ALTER TABLE billing_limit_states ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_limit_states FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON billing_limit_states
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

REVOKE ALL ON billing_limit_states FROM PUBLIC;
REVOKE ALL ON billing_limit_states FROM app_user;
GRANT SELECT, INSERT ON billing_limit_states TO app_user;
GRANT UPDATE (level, epoch, updated_at) ON billing_limit_states TO app_user;
