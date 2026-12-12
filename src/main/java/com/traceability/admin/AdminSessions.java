package com.traceability.admin;

import com.traceability.admin.AdminPrincipal.Stage;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Admin sessions: an opaque random token in the cookie {@code __Host-traced_admin} (Secure, HttpOnly,
 * SameSite=Strict, Path=/), only its peppered hash in {@code admin_sessions}. A signed-in session lasts 30 minutes
 * idle / 8 hours at most; a half-way session (password checked, passkey owed) 5 minutes; an enrollment session 30
 * minutes. Logout revokes the row; "log out all my sessions" revokes every row of the admin.
 */
@Component
public class AdminSessions {

    public static final String COOKIE = "__Host-traced_admin";
    public static final Duration IDLE = Duration.ofMinutes(30);
    public static final Duration ABSOLUTE = Duration.ofHours(8);
    public static final Duration PASSWORD_STAGE = Duration.ofMinutes(5);
    public static final Duration ENROLLING_STAGE = Duration.ofMinutes(30);

    private final AdminDb db;

    public AdminSessions(AdminDb db) {
        this.db = db;
    }

    /** Creates a session row and returns the token (for the cookie only — never logged). */
    public String create(UUID adminUserId, Stage stage, String ip, String userAgent, byte[] credentialId,
                         boolean steppedUp) {
        String token = AdminTokens.newToken();
        Duration ttl = switch (stage) {
            case PASSWORD -> PASSWORD_STAGE;
            case ENROLLING -> ENROLLING_STAGE;
            case SECOND_PASSKEY, FULL -> ABSOLUTE;
        };
        db.jdbc().update("""
                INSERT INTO admin_sessions (token_hash, admin_user_id, stage, absolute_expires_at, step_up_at, ip,
                                            user_agent, credential_id, step_up_credential_id)
                VALUES (?, ?, ?, now() + make_interval(secs => ?), CASE WHEN ? THEN now() END, ?, ?, ?,
                        CASE WHEN ? THEN ?::bytea END)""",
                hash(token), adminUserId, stage.db(), ttl.toSeconds(), steppedUp, ip,
                AdminAudit.clip(userAgent), credentialId, steppedUp, credentialId);
        return token;
    }

    /**
     * The live session for a cookie token, touching last_seen_at; null when unknown, revoked, idle too long, past its
     * absolute expiry or the admin is disabled. Idle applies to every stage.
     */
    public AdminPrincipal resolve(String token) {
        if (!AdminTokens.wellFormed(token)) return null;
        List<AdminPrincipal> rows = db.jdbc().query("""
                UPDATE admin_sessions s SET last_seen_at = now()
                  FROM admin_users u
                 WHERE s.token_hash = ? AND u.id = s.admin_user_id AND u.disabled_at IS NULL
                   AND s.revoked_at IS NULL AND s.absolute_expires_at > now()
                   AND s.last_seen_at > now() - make_interval(secs => ?)
                RETURNING s.id, s.admin_user_id, u.email, s.stage, s.step_up_at""",
                (rs, i) -> new AdminPrincipal(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), Stage.fromDb(rs.getString(4)),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()),
                hash(token), IDLE.toSeconds());
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void revoke(UUID sessionId, String reason) {
        db.jdbc().update("""
                UPDATE admin_sessions SET revoked_at = now(), revoked_reason = ?, pending_ceremony = NULL
                 WHERE id = ? AND revoked_at IS NULL""", reason, sessionId);
    }

    /** Revokes one of the admin's own sessions; false when it isn't theirs or is already over. */
    public boolean revokeOwn(UUID adminUserId, UUID sessionId, String reason) {
        return db.jdbc().update("""
                UPDATE admin_sessions SET revoked_at = now(), revoked_reason = ?, pending_ceremony = NULL
                 WHERE id = ? AND admin_user_id = ? AND revoked_at IS NULL""", reason, sessionId, adminUserId) == 1;
    }

    public int revokeAll(UUID adminUserId, String reason) {
        return db.jdbc().update("""
                UPDATE admin_sessions SET revoked_at = now(), revoked_reason = ?, pending_ceremony = NULL
                 WHERE admin_user_id = ? AND revoked_at IS NULL""", reason, adminUserId);
    }

    public int revokeUsingCredential(UUID adminUserId, byte[] credentialId, String reason) {
        return db.jdbc().update("""
                UPDATE admin_sessions SET revoked_at = now(), revoked_reason = ?, pending_ceremony = NULL
                 WHERE admin_user_id = ? AND credential_id = ? AND revoked_at IS NULL""",
                reason, adminUserId, credentialId);
    }

    public void setStage(UUID sessionId, Stage stage) {
        db.jdbc().update("UPDATE admin_sessions SET stage = ? WHERE id = ? AND revoked_at IS NULL",
                stage.db(), sessionId);
    }

    /** Records a fresh step-up and WHICH passkey made it (A4a: the action hatch checks both against the run). */
    public void markSteppedUp(UUID sessionId, byte[] credentialId) {
        db.jdbc().update("UPDATE admin_sessions SET step_up_at = now(), step_up_credential_id = ? "
                + "WHERE id = ? AND revoked_at IS NULL", credentialId, sessionId);
    }

    /** The passkey of the session's latest step-up (null when none). */
    public byte[] stepUpCredential(UUID sessionId) {
        java.util.List<byte[]> r = db.jdbc().query(
                "SELECT step_up_credential_id FROM admin_sessions WHERE id = ? AND revoked_at IS NULL",
                (rs, i) -> rs.getBytes(1), sessionId);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Stores the WebAuthn ceremony in progress (replacing any earlier one). */
    public void putCeremony(UUID sessionId, String kind, String requestJson) {
        db.jdbc().update("UPDATE admin_sessions SET pending_ceremony = ? WHERE id = ? AND revoked_at IS NULL",
                kind + "\n" + requestJson, sessionId);
    }

    /** Takes (reads and clears) the ceremony in progress of that kind — single use; null when none. */
    public String takeCeremony(UUID sessionId, String kind) {
        return db.inTx(() -> {
            List<String> v = db.jdbc().queryForList(
                    "SELECT pending_ceremony FROM admin_sessions WHERE id = ? AND revoked_at IS NULL FOR UPDATE",
                    String.class, sessionId);
            if (v.isEmpty() || v.get(0) == null) return null;
            db.jdbc().update("UPDATE admin_sessions SET pending_ceremony = NULL WHERE id = ?", sessionId);
            String stored = v.get(0);
            String prefix = kind + "\n";
            return stored.startsWith(prefix) ? stored.substring(prefix.length()) : null;
        });
    }

    /** The admin's live sessions, newest first. */
    public List<Map<String, Object>> listLive(UUID adminUserId, UUID currentSessionId) {
        return db.jdbc().query("""
                SELECT id, stage, created_at, last_seen_at, absolute_expires_at, ip, user_agent
                  FROM admin_sessions
                 WHERE admin_user_id = ? AND revoked_at IS NULL AND absolute_expires_at > now()
                   AND last_seen_at > now() - make_interval(secs => ?)
                 ORDER BY created_at DESC, id DESC""",
                (rs, i) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return Map.<String, Object>of(
                            "id", id,
                            "stage", rs.getString("stage"),
                            "createdAt", iso(rs.getTimestamp("created_at")),
                            "lastSeenAt", iso(rs.getTimestamp("last_seen_at")),
                            "expiresAt", iso(rs.getTimestamp("absolute_expires_at")),
                            "ip", rs.getString("ip") == null ? "" : rs.getString("ip"),
                            "userAgent", rs.getString("user_agent") == null ? "" : rs.getString("user_agent"),
                            "current", id.equals(currentSessionId));
                },
                adminUserId, IDLE.toSeconds());
    }

    /** True when the admin had a signed-in session from this user agent before. */
    public boolean knownUserAgent(UUID adminUserId, String userAgent) {
        Boolean known = db.jdbc().queryForObject("""
                SELECT EXISTS (SELECT 1 FROM admin_sessions
                                WHERE admin_user_id = ? AND stage IN ('full', 'second_passkey')
                                  AND user_agent IS NOT DISTINCT FROM ?)""",
                Boolean.class, adminUserId, AdminAudit.clip(userAgent));
        return Boolean.TRUE.equals(known);
    }

    public ResponseCookie cookie(String token) {
        return ResponseCookie.from(COOKIE, token).path("/").secure(true).httpOnly(true).sameSite("Strict").build();
    }

    public ResponseCookie clearCookie() {
        return ResponseCookie.from(COOKIE, "").path("/").secure(true).httpOnly(true).sameSite("Strict")
                .maxAge(0).build();
    }

    private byte[] hash(String token) {
        return AdminTokens.hash(db.settings().pepper(), AdminTokens.SESSION, token);
    }

    static String iso(Timestamp t) {
        return t == null ? "" : t.toInstant().toString();
    }
}
