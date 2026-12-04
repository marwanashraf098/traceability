-- Super admin A1b — admin foundation (2026-12-03). Approved design: Step 0 decisions 2–6, 8, 9.
--
-- A separate database role for the admin panel, and the admin panel's own identity tables. Nothing here is a tenant
-- table and nothing tenant-scoped changes. No DEFINER hatch.
--
--   traced_admin  NOLOGIN here. LOGIN + password are set by ops from ADMIN_DB_PASSWORD (never in SQL):
--                   ALTER ROLE traced_admin LOGIN PASSWORD '…';
--                 NOT BYPASSRLS: every admin table below has RLS + FORCE with a policy TO traced_admin only, so the
--                 role reads / writes these tables and nothing else (no grant on any tenant table).
--   app_user / anon / authenticated / PUBLIC: nothing on any admin table (V1's default privileges would otherwise
--                 give app_user full DML on every new table — revoked explicitly below).
--
-- pg_read_all_stats (NOT pg_monitor) is granted when the migrating role may grant it; otherwise a NOTICE says so and
-- ops runs the GRANT (scripts/ops/2026-12-03-admin-a1b-role.sql).

SET LOCAL lock_timeout = '5s';

DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'traced_admin') THEN
        CREATE ROLE traced_admin NOLOGIN NOBYPASSRLS NOSUPERUSER NOCREATEDB NOCREATEROLE;
    END IF;
END $$;

GRANT USAGE ON SCHEMA public TO traced_admin;

-- ── admin_users ─────────────────────────────────────────────────────────────────────────────────────────────────
-- password_hash NULL until the founder sets it on the enrollment page. webauthn_user_handle: random 32 bytes, the
-- WebAuthn user handle (never the id or the email).
CREATE TABLE admin_users (
    id                   uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    email                text        NOT NULL,
    password_hash        text,
    role                 text        NOT NULL DEFAULT 'founder' CHECK (role IN ('founder')),
    webauthn_user_handle bytea       NOT NULL UNIQUE CHECK (octet_length(webauthn_user_handle) = 32),
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    disabled_at          timestamptz,
    CONSTRAINT admin_users_email_lower CHECK (email = lower(btrim(email)) AND email LIKE '%_@_%')
);
CREATE UNIQUE INDEX admin_users_email_key ON admin_users (email);

-- ── admin_webauthn_credentials (Yubico RegisteredCredential model) ───────────────────────────────────────────────
-- A removed passkey keeps its row (removed_at) — traced_admin has no DELETE.
CREATE TABLE admin_webauthn_credentials (
    id                 uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    admin_user_id      uuid        NOT NULL REFERENCES admin_users(id),
    credential_id      bytea       NOT NULL,
    public_key_cose    bytea       NOT NULL,
    sign_count         bigint      NOT NULL DEFAULT 0 CHECK (sign_count >= 0),
    transports         text[]      NOT NULL DEFAULT '{}',
    nickname           text        NOT NULL CHECK (length(nickname) BETWEEN 1 AND 60),
    created_at         timestamptz NOT NULL DEFAULT now(),
    last_used_at       timestamptz,
    removed_at         timestamptz
);
CREATE UNIQUE INDEX admin_webauthn_credentials_credential_id_key ON admin_webauthn_credentials (credential_id);
CREATE INDEX admin_webauthn_credentials_user_idx ON admin_webauthn_credentials (admin_user_id) WHERE removed_at IS NULL;

-- ── admin_sessions ──────────────────────────────────────────────────────────────────────────────────────────────
-- token_hash = HMAC-SHA256(ADMIN_SESSION_PEPPER, token); the token itself is only ever in the cookie.
-- stage: password (password checked, passkey still owed) → full; enrolling (an enrollment link was opened);
-- second_passkey (signed in with the only passkey — must add a second before anything else).
-- pending_ceremony: the WebAuthn request (registration / assertion options JSON) of the ceremony in progress.
CREATE TABLE admin_sessions (
    id                  uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    token_hash          bytea       NOT NULL CHECK (octet_length(token_hash) = 32),
    admin_user_id       uuid        NOT NULL REFERENCES admin_users(id),
    stage               text        NOT NULL CHECK (stage IN ('password', 'enrolling', 'second_passkey', 'full')),
    created_at          timestamptz NOT NULL DEFAULT now(),
    last_seen_at        timestamptz NOT NULL DEFAULT now(),
    absolute_expires_at timestamptz NOT NULL,
    step_up_at          timestamptz,
    ip                  text,
    user_agent          text,
    credential_id       bytea,
    pending_ceremony    text,
    revoked_at          timestamptz,
    revoked_reason      text
);
CREATE UNIQUE INDEX admin_sessions_token_hash_key ON admin_sessions (token_hash);
CREATE INDEX admin_sessions_user_idx ON admin_sessions (admin_user_id, created_at DESC);

-- ── admin_login_attempts (lockout: per admin and per IP) ────────────────────────────────────────────────────────
-- admin_user_id NULL = the email matched no admin. Never the typed email or password.
CREATE TABLE admin_login_attempts (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    admin_user_id uuid        REFERENCES admin_users(id),
    ip            text        NOT NULL,
    step          text        NOT NULL CHECK (step IN ('password', 'passkey')),
    succeeded     boolean     NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX admin_login_attempts_user_idx ON admin_login_attempts (admin_user_id, created_at DESC);
CREATE INDEX admin_login_attempts_ip_idx   ON admin_login_attempts (ip, created_at DESC);

-- ── admin_enrollment_tokens (CLI-issued, 15 min, single use) ────────────────────────────────────────────────────
CREATE TABLE admin_enrollment_tokens (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    token_hash    bytea       NOT NULL CHECK (octet_length(token_hash) = 32),
    admin_user_id uuid        NOT NULL REFERENCES admin_users(id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL,
    used_at       timestamptz,
    CHECK (expires_at <= created_at + interval '15 minutes')
);
CREATE UNIQUE INDEX admin_enrollment_tokens_hash_key ON admin_enrollment_tokens (token_hash);

-- ── admin_audit_log (append-only — even the owner can't UPDATE / DELETE / TRUNCATE) ─────────────────────────────
CREATE TABLE admin_audit_log (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    admin_user_id uuid        REFERENCES admin_users(id),
    action        text        NOT NULL CHECK (action ~ '^[a-z][a-z0-9_]{1,63}$'),
    ip            text,
    user_agent    text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    details       jsonb       NOT NULL DEFAULT '{}'::jsonb
);
CREATE INDEX admin_audit_log_user_idx ON admin_audit_log (admin_user_id, created_at DESC);

CREATE FUNCTION admin_audit_log_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'admin_audit_log is append-only (% refused)', TG_OP;
END $$;
REVOKE ALL ON FUNCTION admin_audit_log_append_only() FROM PUBLIC;
CREATE TRIGGER admin_audit_log_append_only BEFORE UPDATE OR DELETE ON admin_audit_log
    FOR EACH ROW EXECUTE FUNCTION admin_audit_log_append_only();
CREATE TRIGGER admin_audit_log_no_truncate BEFORE TRUNCATE ON admin_audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION admin_audit_log_append_only();

-- ── Grants: nobody but traced_admin, and traced_admin only what it needs ───────────────────────────────────────
DO $$
DECLARE t text; r text;
BEGIN
    FOREACH t IN ARRAY ARRAY['admin_users', 'admin_webauthn_credentials', 'admin_sessions', 'admin_login_attempts',
                             'admin_enrollment_tokens', 'admin_audit_log'] LOOP
        EXECUTE format('REVOKE ALL ON %I FROM PUBLIC', t);
        FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated'] LOOP
            IF EXISTS (SELECT FROM pg_roles WHERE rolname = r) THEN
                EXECUTE format('REVOKE ALL ON %I FROM %I', t, r);
            END IF;
        END LOOP;
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    END LOOP;
END $$;

GRANT SELECT, INSERT                                         ON admin_users TO traced_admin;
GRANT UPDATE (password_hash, disabled_at, updated_at)        ON admin_users TO traced_admin;
GRANT SELECT, INSERT                                         ON admin_webauthn_credentials TO traced_admin;
GRANT UPDATE (sign_count, last_used_at, removed_at)          ON admin_webauthn_credentials TO traced_admin;
GRANT SELECT, INSERT                                         ON admin_sessions TO traced_admin;
GRANT UPDATE (stage, last_seen_at, step_up_at, credential_id, pending_ceremony, revoked_at, revoked_reason)
                                                             ON admin_sessions TO traced_admin;
GRANT SELECT, INSERT                                         ON admin_login_attempts TO traced_admin;
GRANT SELECT, INSERT                                         ON admin_enrollment_tokens TO traced_admin;
GRANT UPDATE (used_at)                                       ON admin_enrollment_tokens TO traced_admin;
GRANT SELECT, INSERT                                         ON admin_audit_log TO traced_admin;

-- RLS policies: TO traced_admin only — any other role without BYPASSRLS sees and writes nothing, FORCE included.
CREATE POLICY admin_only ON admin_users                FOR ALL TO traced_admin USING (true) WITH CHECK (true);
CREATE POLICY admin_only ON admin_webauthn_credentials FOR ALL TO traced_admin USING (true) WITH CHECK (true);
CREATE POLICY admin_only ON admin_sessions             FOR ALL TO traced_admin USING (true) WITH CHECK (true);
CREATE POLICY admin_only ON admin_login_attempts       FOR ALL TO traced_admin USING (true) WITH CHECK (true);
CREATE POLICY admin_only ON admin_enrollment_tokens    FOR ALL TO traced_admin USING (true) WITH CHECK (true);
CREATE POLICY admin_only ON admin_audit_log            FOR ALL TO traced_admin USING (true) WITH CHECK (true);

-- ── pg_read_all_stats (for the Health screen, later slices) ─────────────────────────────────────────────────────
DO $$ BEGIN
    IF (SELECT rolsuper FROM pg_roles WHERE rolname = current_user)
       OR pg_has_role(current_user, 'pg_read_all_stats', 'USAGE WITH ADMIN OPTION') THEN
        GRANT pg_read_all_stats TO traced_admin;
    ELSE
        RAISE NOTICE 'V267: % may not grant pg_read_all_stats — ops runs: GRANT pg_read_all_stats TO traced_admin;',
            current_user;
    END IF;
END $$;
