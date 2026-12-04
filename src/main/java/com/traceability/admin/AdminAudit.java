package com.traceability.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * The ONE writer of {@code admin_audit_log} (append-only — the table's trigger refuses UPDATE / DELETE / TRUNCATE even
 * for the owner). Details never carry a password, token, enrollment link, passkey material or a typed email.
 *
 * <p>Actions (A1b): login_password_ok, login_failed, login_succeeded, login_blocked, lockout, logout, session_revoked,
 * sessions_revoked_all, step_up, step_up_failed, enrollment_started, enrollment_link_refused, enrollment_completed,
 * password_set, passkey_added, passkey_removed, passkey_registration_failed, cli_create_user, cli_disable_user,
 * cli_reset_passkeys.
 */
@Component
public class AdminAudit {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminDb db;

    public AdminAudit(AdminDb db) {
        this.db = db;
    }

    public void record(UUID adminUserId, String action, String ip, String userAgent, Map<String, ?> details) {
        db.jdbc().update("""
                INSERT INTO admin_audit_log (admin_user_id, action, ip, user_agent, details)
                VALUES (?, ?, ?, ?, ?::jsonb)""",
                adminUserId, action, ip, clip(userAgent), json(details));
    }

    static String json(Map<String, ?> details) {
        try {
            return JSON.writeValueAsString(details == null ? Map.of() : details);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String clip(String ua) {
        if (ua == null) return null;
        return ua.length() > 400 ? ua.substring(0, 400) : ua;
    }
}
