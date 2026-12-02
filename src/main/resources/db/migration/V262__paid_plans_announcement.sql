-- ============================================================
-- V262 — Paid plans announcement (2026-12-02): the per-USER record of the login popup ("Got it" / Esc) and of the
--   top bar's dismiss (×), so neither reappears on another device. One row per user (PK tenant_id, user_id).
--   Written only by billing.PaidPlansAnnouncement (the caller's own user id from the JWT, never a request field).
--   Tenant RLS (NULLIF pattern) + FORCE; user_id references users through the composite (id, tenant_id) key (V220),
--   so a row can never name another tenant's user.
--   app_user: SELECT / INSERT, UPDATE of the two timestamps (+ updated_at) only — no DELETE, no TRUNCATE.
-- ============================================================

CREATE TABLE paid_plans_announcement_state (
    tenant_id         uuid        NOT NULL REFERENCES tenants(id),
    user_id           uuid        NOT NULL,
    popup_seen_at     timestamptz,
    bar_dismissed_at  timestamptz,
    updated_at        timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, user_id),
    FOREIGN KEY (user_id, tenant_id) REFERENCES users (id, tenant_id)
);

ALTER TABLE paid_plans_announcement_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE paid_plans_announcement_state FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON paid_plans_announcement_state
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

REVOKE ALL ON paid_plans_announcement_state FROM PUBLIC;
REVOKE ALL ON paid_plans_announcement_state FROM app_user;
GRANT SELECT, INSERT ON paid_plans_announcement_state TO app_user;
-- UPDATE only on the state columns: a row's tenant / user never change.
GRANT UPDATE (popup_seen_at, bar_dismissed_at, updated_at) ON paid_plans_announcement_state TO app_user;

COMMENT ON TABLE paid_plans_announcement_state IS
    'Paid plans announcement (V262): per-user popup seen / top bar dismissed. Written only by '
    'billing.PaidPlansAnnouncement. No DELETE for app_user.';
