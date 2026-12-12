-- V295 — Sign-in and password reset find an account whatever the letter case of its email.
--
-- Bug (ClickUp 123ru7v2j7r, 2026-12): users.email is stored exactly as typed at signup / invite
-- (never lowercased). auth_lookup_user (V1) and verify_and_consume_reset_code (V86) matched it
-- with "email = p_email" — case-sensitive. An owner who signed up as "Tina@Example.com" and types
-- "tina@example.com" (or whose phone keyboard capitalises the first letter the other way) got no
-- reset code (the request answers 200 either way, so nothing told them why) and could not log in.
--
-- Rule (both hatches, the same words — keep them in step):
--   1. an ACTIVE user whose email equals the trimmed input exactly → that user (as before);
--   2. else ACTIVE users whose lower(email) = lower(trimmed input) → that user ONLY when exactly
--      one matches. Two accounts that differ only in letter case are never guessed between:
--      no row, the same answer as an unknown email.
-- users_email_unique (V42) is still case-sensitive, so rule 1 returns at most one row and rule 2
-- returns at most one by construction — auth_lookup_user never returns two rows (AuthService's
-- queryForObject would 500).
--
-- Not a new hatch: the same two SECURITY DEFINER functions, same signatures, owner, grants,
-- search_path and return shape. admin_users_lower_email_idx (V278, lower(email)) serves rule 2.
-- Nothing stored changes: no email is rewritten by this migration.

CREATE OR REPLACE FUNCTION auth_lookup_user(p_email text)
RETURNS TABLE (
    user_id       uuid,
    tenant_id     uuid,
    password_hash text,
    role          user_role,
    active        boolean
)
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
    WITH input AS (SELECT btrim(p_email) AS e),
    exact AS (
        SELECT u.id, u.tenant_id, u.password_hash, u.role, u.active
        FROM users u, input i
        WHERE u.email = i.e AND u.active = true
    ),
    folded AS (
        SELECT u.id, u.tenant_id, u.password_hash, u.role, u.active
        FROM users u, input i
        WHERE lower(u.email) = lower(i.e) AND u.active = true
    )
    SELECT * FROM exact
    UNION ALL
    SELECT * FROM folded
    WHERE NOT EXISTS (SELECT 1 FROM exact)
      AND (SELECT count(*) FROM folded) = 1;
$$;

CREATE OR REPLACE FUNCTION verify_and_consume_reset_code(p_email text, p_code_hash text)
RETURNS TABLE(user_id uuid, tenant_id uuid)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_email      text := btrim(p_email);
    v_user_id    uuid;
    v_tenant_id  uuid;
    v_code_id    uuid;
    v_code_hash  text;
    v_attempts   integer;
    v_matches    integer;
BEGIN
    -- Same rule as auth_lookup_user (V295): exact first, else a single case-insensitive match.
    SELECT u.id, u.tenant_id INTO v_user_id, v_tenant_id
    FROM users u
    WHERE u.email = v_email AND u.active = true;

    IF NOT FOUND THEN
        SELECT count(*) INTO v_matches
        FROM users u
        WHERE lower(u.email) = lower(v_email) AND u.active = true;

        IF v_matches <> 1 THEN
            RETURN;
        END IF;

        SELECT u.id, u.tenant_id INTO v_user_id, v_tenant_id
        FROM users u
        WHERE lower(u.email) = lower(v_email) AND u.active = true;
    END IF;

    SELECT prc.id, prc.code_hash, prc.attempt_count
    INTO   v_code_id, v_code_hash, v_attempts
    FROM   password_reset_codes prc
    WHERE  prc.user_id = v_user_id
      AND  prc.consumed_at IS NULL
      AND  prc.expires_at > now()
    ORDER BY prc.created_at DESC, prc.id DESC
    LIMIT 1
    FOR UPDATE;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    IF v_attempts >= 5 THEN
        RETURN; -- locked — even a correct code is rejected while locked
    END IF;

    IF v_code_hash <> p_code_hash THEN
        UPDATE password_reset_codes SET attempt_count = attempt_count + 1 WHERE id = v_code_id;
        RETURN;
    END IF;

    UPDATE password_reset_codes SET consumed_at = now() WHERE id = v_code_id;

    UPDATE password_reset_codes prc2
    SET consumed_at = now()
    WHERE prc2.user_id = v_user_id
      AND prc2.id <> v_code_id
      AND prc2.consumed_at IS NULL;

    RETURN QUERY SELECT v_user_id, v_tenant_id;
END;
$$;

-- CREATE OR REPLACE keeps owner and grants; restated so the lockdown is visible here too (V259).
REVOKE ALL ON FUNCTION auth_lookup_user(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION auth_lookup_user(text) TO app_user;
REVOKE ALL ON FUNCTION verify_and_consume_reset_code(text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION verify_and_consume_reset_code(text, text) TO app_user;
