package com.traceability.admin;

import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal.Stage;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.data.AuthenticatorTransport;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Enrollment (CLI link → password → two passkeys) and passkey management.
 *
 * <ul>
 *   <li>An enrollment link (issued by {@link AdminCli} only, printed to the terminal, 15 minutes) is consumed when it is
 *       opened — single use — and only for an active admin with ZERO passkeys.</li>
 *   <li>Every founder needs at least two passkeys: enrollment asks for both; a sign-in with only one lands in the
 *       {@code second_passkey} stage, which can do nothing but register the second.</li>
 *   <li>Adding a passkey while signed in, and removing one, need a step-up (a passkey assertion within 5 minutes).
 *       A passkey can't be removed when it would leave fewer than two.</li>
 *   <li>Every passkey added or removed emails every active admin.</li>
 * </ul>
 */
@Service
public class AdminAccountService {

    static final int MIN_PASSWORD = 12;
    static final int MAX_PASSWORD = 128;
    static final int MIN_PASSKEYS = 2;

    private final AdminDb db;
    private final AdminSessions sessions;
    private final AdminWebAuthn webauthn;
    private final AdminAudit audit;
    private final AdminMailer mailer;
    private final AdminLoginService login;
    private final PasswordEncoder encoder;

    public AdminAccountService(AdminDb db, AdminSessions sessions, AdminWebAuthn webauthn, AdminAudit audit,
                               AdminMailer mailer, AdminLoginService login, PasswordEncoder encoder) {
        this.db = db;
        this.sessions = sessions;
        this.webauthn = webauthn;
        this.audit = audit;
        this.mailer = mailer;
        this.login = login;
        this.encoder = encoder;
    }

    public record EnrollStarted(String token, String email, boolean needsPassword) {}

    // ── Enrollment ─────────────────────────────────────────────────────────────────────────────────────────────
    public EnrollStarted startEnrollment(String token, Client c) {
        if (login.ipLocked(c.ip())) throw AdminException.tooManyAttempts();
        if (!AdminTokens.wellFormed(token)) throw invalidLink();
        byte[] hash = AdminTokens.hash(db.settings().pepper(), AdminTokens.ENROLLMENT, token);
        record Link(UUID id, UUID adminId, String email, boolean usable, boolean needsPassword) {}
        Link link = db.inTx(() -> {
            List<Link> rows = db.jdbc().query("""
                    SELECT t.id, u.id, u.email,
                           t.used_at IS NULL AND t.expires_at > now() AND u.disabled_at IS NULL
                             AND NOT EXISTS (SELECT 1 FROM admin_webauthn_credentials c
                                              WHERE c.admin_user_id = u.id AND c.removed_at IS NULL),
                           u.password_hash IS NULL
                      FROM admin_enrollment_tokens t JOIN admin_users u ON u.id = t.admin_user_id
                     WHERE t.token_hash = ? FOR UPDATE OF t""",
                    (rs, i) -> new Link(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                            rs.getBoolean(4), rs.getBoolean(5)), (Object) hash);
            if (rows.isEmpty()) return null;
            Link l = rows.get(0);
            if (l.usable()) db.jdbc().update("UPDATE admin_enrollment_tokens SET used_at = now() WHERE id = ?", l.id());
            return l;
        });
        if (link == null) {
            db.jdbc().update("INSERT INTO admin_login_attempts (admin_user_id, ip, step, succeeded) VALUES (NULL, ?, 'password', false)",
                    c.ip());
            audit.record(null, "enrollment_link_refused", c.ip(), c.userAgent(), Map.of("reason", "unknown"));
            throw invalidLink();
        }
        if (!link.usable()) {
            audit.record(link.adminId(), "enrollment_link_refused", c.ip(), c.userAgent(),
                    Map.of("reason", "used_expired_or_enrolled"));
            throw invalidLink();
        }
        String sessionToken = sessions.create(link.adminId(), Stage.ENROLLING, c.ip(), c.userAgent(), null, false);
        audit.record(link.adminId(), "enrollment_started", c.ip(), c.userAgent(), Map.of());
        return new EnrollStarted(sessionToken, link.email(), link.needsPassword());
    }

    public void setPassword(AdminPrincipal p, String password, Client c) {
        if (password == null || password.length() < MIN_PASSWORD || password.length() > MAX_PASSWORD) {
            throw AdminException.badRequest("PASSWORD_INVALID",
                    "Use " + MIN_PASSWORD + " to " + MAX_PASSWORD + " characters.");
        }
        int n = db.jdbc().update("""
                UPDATE admin_users SET password_hash = ?, updated_at = now()
                 WHERE id = ? AND password_hash IS NULL AND disabled_at IS NULL""",
                encoder.encode(password), p.adminUserId());
        if (n == 0) throw AdminException.conflict("PASSWORD_ALREADY_SET", "Your password is already set.");
        audit.record(p.adminUserId(), "password_set", c.ip(), c.userAgent(), Map.of());
    }

    // ── Passkeys ───────────────────────────────────────────────────────────────────────────────────────────────
    public String registrationOptions(AdminPrincipal p) {
        requireCanRegister(p);
        byte[] handle = db.jdbc().queryForObject(
                "SELECT webauthn_user_handle FROM admin_users WHERE id = ?", byte[].class, p.adminUserId());
        String req = webauthn.startRegistration(p.email(), handle);
        sessions.putCeremony(p.sessionId(), AdminWebAuthn.REGISTRATION, req);
        return webauthn.creationJson(req);
    }

    /** @return what the screen does next: second_passkey | sign_in | done */
    public String finishRegistration(AdminPrincipal p, String responseJson, String nickname, Client c) {
        requireCanRegister(p);
        String name = nickname == null ? "" : nickname.trim();
        if (name.isEmpty() || name.length() > 60) {
            throw AdminException.badRequest("NICKNAME_INVALID", "Give this passkey a name (up to 60 characters).");
        }
        String req = sessions.takeCeremony(p.sessionId(), AdminWebAuthn.REGISTRATION);
        if (req == null || responseJson == null || responseJson.length() > 32_768) {
            audit.record(p.adminUserId(), "passkey_registration_failed", c.ip(), c.userAgent(),
                    Map.of("reason", "no_ceremony"));
            throw registrationFailed();
        }
        RegistrationResult r;
        try {
            r = webauthn.finishRegistration(req, responseJson);
        } catch (AdminWebAuthn.CeremonyFailed e) {
            audit.record(p.adminUserId(), "passkey_registration_failed", c.ip(), c.userAgent(),
                    Map.of("reason", e.getMessage()));
            throw registrationFailed();
        }
        String[] transports = r.getKeyId().getTransports().map(java.util.Collection::stream).orElseGet(java.util.stream.Stream::empty)
                .map(AuthenticatorTransport::getId).sorted().toArray(String[]::new);
        try {
            db.jdbc().update("""
                    INSERT INTO admin_webauthn_credentials (admin_user_id, credential_id, public_key_cose, sign_count,
                                                            transports, nickname)
                    VALUES (?, ?, ?, ?, ?, ?)""",
                    p.adminUserId(), r.getKeyId().getId().getBytes(), r.getPublicKeyCose().getBytes(),
                    r.getSignatureCount(), transports, name);
        } catch (DuplicateKeyException e) {
            throw AdminException.conflict("PASSKEY_EXISTS", "This passkey is already registered.");
        }
        int count = login.activePasskeys(p.adminUserId());
        audit.record(p.adminUserId(), "passkey_added", c.ip(), c.userAgent(),
                Map.of("passkey", name, "passkeys", count, "stage", p.stage().db()));
        mailer.notifyAllAdmins("Passkey added", List.of(
                "Admin: " + p.email(), "Passkey: " + name, "Passkeys now: " + count, "IP: " + c.ip()));

        if (p.stage() == Stage.ENROLLING) {
            if (count < MIN_PASSKEYS) return "second_passkey";
            sessions.revoke(p.sessionId(), "enrollment_complete");
            audit.record(p.adminUserId(), "enrollment_completed", c.ip(), c.userAgent(), Map.of("passkeys", count));
            return "sign_in";
        }
        if (p.stage() == Stage.SECOND_PASSKEY && count >= MIN_PASSKEYS) {
            sessions.setStage(p.sessionId(), Stage.FULL);
        }
        return count >= MIN_PASSKEYS ? "done" : "second_passkey";
    }

    public List<Map<String, Object>> listPasskeys(UUID adminId) {
        return db.jdbc().query("""
                SELECT id, nickname, created_at, last_used_at, transports FROM admin_webauthn_credentials
                 WHERE admin_user_id = ? AND removed_at IS NULL ORDER BY created_at, id""",
                (rs, i) -> Map.<String, Object>of(
                        "id", rs.getObject("id", UUID.class),
                        "nickname", rs.getString("nickname"),
                        "createdAt", AdminSessions.iso(rs.getTimestamp("created_at")),
                        "lastUsedAt", AdminSessions.iso(rs.getTimestamp("last_used_at")),
                        "transports", List.of((Object[]) rs.getArray("transports").getArray())),
                adminId);
    }

    public void removePasskey(AdminPrincipal p, UUID credentialRowId, Client c) {
        requireStepUp(p);
        record Removed(String nickname, byte[] credentialId) {}
        Removed removed = db.inTx(() -> {
            // Lock the admin's live passkeys so two removals can't both pass the "at least two" check.
            List<UUID> live = db.jdbc().queryForList("""
                    SELECT id FROM admin_webauthn_credentials WHERE admin_user_id = ? AND removed_at IS NULL
                     ORDER BY id FOR UPDATE""", UUID.class, p.adminUserId());
            if (!live.contains(credentialRowId)) throw AdminException.notFound();
            if (live.size() <= MIN_PASSKEYS) {
                throw AdminException.conflict("LAST_PASSKEYS",
                        "You need at least two passkeys. Add another before removing this one.");
            }
            return db.jdbc().queryForObject("""
                    UPDATE admin_webauthn_credentials SET removed_at = now() WHERE id = ?
                    RETURNING nickname, credential_id""",
                    (rs, i) -> new Removed(rs.getString(1), rs.getBytes(2)), credentialRowId);
        });
        int revoked = sessions.revokeUsingCredential(p.adminUserId(), removed.credentialId(), "passkey_removed");
        audit.record(p.adminUserId(), "passkey_removed", c.ip(), c.userAgent(),
                Map.of("passkey", removed.nickname(), "sessions_revoked", revoked));
        mailer.notifyAllAdmins("Passkey removed", List.of(
                "Admin: " + p.email(), "Passkey: " + removed.nickname(), "IP: " + c.ip()));
    }

    private void requireCanRegister(AdminPrincipal p) {
        switch (p.stage()) {
            case ENROLLING -> {
                Boolean hasPassword = db.jdbc().queryForObject(
                        "SELECT password_hash IS NOT NULL FROM admin_users WHERE id = ?", Boolean.class,
                        p.adminUserId());
                if (!Boolean.TRUE.equals(hasPassword)) {
                    throw AdminException.conflict("PASSWORD_FIRST", "Set your password first.");
                }
            }
            case SECOND_PASSKEY -> { }
            case FULL -> requireStepUp(p);
            default -> throw new AdminException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed.");
        }
    }

    private static void requireStepUp(AdminPrincipal p) {
        if (!p.steppedUp(Instant.now())) throw AdminException.stepUpRequired();
    }

    private static AdminException invalidLink() {
        return AdminException.badRequest("ENROLLMENT_LINK_INVALID",
                "This link is not valid any more. Ask for a new one.");
    }

    private static AdminException registrationFailed() {
        return AdminException.badRequest("PASSKEY_REGISTRATION_FAILED",
                "The passkey couldn't be registered. Try again.");
    }
}
