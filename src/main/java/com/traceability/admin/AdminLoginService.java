package com.traceability.admin;

import com.traceability.admin.AdminPrincipal.Stage;
import com.yubico.webauthn.AssertionResult;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Admin sign-in: email + password, then a REQUIRED passkey assertion (user verification required). No TOTP.
 *
 * <p>Lockout: {@value #MAX_FAILURES} failures (password or passkey) in {@value #WINDOW_MINUTES} minutes — per admin
 * (counted since that admin's last complete sign-in) or per IP — lock sign-in for 15 minutes and email every active
 * admin (once, when the limit is reached). Every error is the same generic message; the IP lock alone says "too many
 * attempts" (it reveals nothing about any email).
 */
@Service
public class AdminLoginService {

    static final int MAX_FAILURES = 5;
    static final int WINDOW_MINUTES = 15;

    /** Hash of a random password — compared when the email matches no admin, so both paths cost one Argon2 check. */
    private final String dummyHash;

    private final AdminDb db;
    private final AdminSessions sessions;
    private final AdminWebAuthn webauthn;
    private final AdminAudit audit;
    private final AdminMailer mailer;
    private final PasswordEncoder encoder;

    public AdminLoginService(AdminDb db, AdminSessions sessions, AdminWebAuthn webauthn, AdminAudit audit,
                             AdminMailer mailer, PasswordEncoder encoder) {
        this.db = db;
        this.sessions = sessions;
        this.webauthn = webauthn;
        this.audit = audit;
        this.mailer = mailer;
        this.encoder = encoder;
        this.dummyHash = encoder.encode(AdminTokens.newToken());
    }

    public record Client(String ip, String userAgent) {}

    public record Started(String token, String next) {}

    record AdminRow(UUID id, String email, String passwordHash, byte[] userHandle) {}

    // ── Step 1: password ────────────────────────────────────────────────────────────────────────────────────────
    public Started password(String email, String password, Client c) {
        if (ipLocked(c.ip())) {
            audit.record(null, "login_blocked", c.ip(), c.userAgent(), Map.of("reason", "ip_locked"));
            throw AdminException.tooManyAttempts();
        }
        String normalized = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        AdminRow a = normalized.isEmpty() || normalized.length() > 320 ? null : find(normalized);
        String hash = a != null && a.passwordHash() != null ? a.passwordHash() : dummyHash;
        boolean ok = password != null && password.length() <= 1024 && encoder.matches(password, hash)
                && a != null && a.passwordHash() != null;

        if (a != null && adminLocked(a.id())) {
            audit.record(a.id(), "login_blocked", c.ip(), c.userAgent(), Map.of("reason", "admin_locked"));
            throw AdminException.signInFailed();
        }
        if (!ok) {
            fail(a == null ? null : a.id(), "password", a == null ? "unknown_or_disabled" : "wrong_password", c);
            throw AdminException.signInFailed();
        }
        if (activePasskeys(a.id()) == 0) {
            // Not enrolled (or passkeys reset): the enrollment link is the only way in.
            fail(a.id(), "password", "no_passkey", c);
            throw AdminException.signInFailed();
        }
        db.jdbc().update("INSERT INTO admin_login_attempts (admin_user_id, ip, step, succeeded) VALUES (?, ?, 'password', true)",
                a.id(), c.ip());
        String token = sessions.create(a.id(), Stage.PASSWORD, c.ip(), c.userAgent(), null, false);
        audit.record(a.id(), "login_password_ok", c.ip(), c.userAgent(), Map.of());
        return new Started(token, "passkey");
    }

    // ── Step 2: passkey ─────────────────────────────────────────────────────────────────────────────────────────
    public String passkeyOptions(AdminPrincipal p) {
        String req = webauthn.startAssertion(p.email());
        sessions.putCeremony(p.sessionId(), AdminWebAuthn.ASSERTION, req);
        return webauthn.requestJson(req);
    }

    public Started passkeyFinish(AdminPrincipal p, String responseJson, Client c) {
        if (ipLocked(c.ip()) || adminLocked(p.adminUserId())) {
            sessions.revoke(p.sessionId(), "locked");
            audit.record(p.adminUserId(), "login_blocked", c.ip(), c.userAgent(), Map.of("reason", "locked"));
            throw AdminException.signInFailed();
        }
        AssertionResult r = verify(p, responseJson, c, "login_failed");
        byte[] credId = r.getCredential().getCredentialId().getBytes();
        boolean newBrowser = !sessions.knownUserAgent(p.adminUserId(), c.userAgent());
        boolean newCredential = Boolean.TRUE.equals(db.jdbc().queryForObject(
                "SELECT last_used_at IS NULL FROM admin_webauthn_credentials WHERE credential_id = ?",
                Boolean.class, (Object) credId));
        String nickname = useCredential(credId, r.getSignatureCount());
        db.jdbc().update("INSERT INTO admin_login_attempts (admin_user_id, ip, step, succeeded) VALUES (?, ?, 'passkey', true)",
                p.adminUserId(), c.ip());
        sessions.revoke(p.sessionId(), "signed_in");
        Stage stage = activePasskeys(p.adminUserId()) >= 2 ? Stage.FULL : Stage.SECOND_PASSKEY;
        String token = sessions.create(p.adminUserId(), stage, c.ip(), c.userAgent(), credId, true);
        audit.record(p.adminUserId(), "login_succeeded", c.ip(), c.userAgent(),
                Map.of("passkey", nickname, "new_passkey", newCredential, "new_browser", newBrowser,
                        "stage", stage.db()));
        if (newCredential || newBrowser) {
            mailer.notifyAllAdmins("New sign-in", List.of(
                    "Admin: " + p.email(),
                    "Passkey: " + nickname + (newCredential ? " (first sign-in with this passkey)" : ""),
                    "Browser: " + (c.userAgent() == null ? "unknown" : AdminAudit.clip(c.userAgent()))
                            + (newBrowser ? " (new)" : ""),
                    "IP: " + c.ip()));
        }
        return new Started(token, stage == Stage.FULL ? "done" : "second_passkey");
    }

    // ── Step-up (fresh passkey within 5 minutes) ───────────────────────────────────────────────────────────────
    public String stepUpOptions(AdminPrincipal p) {
        return passkeyOptions(p);
    }

    public void stepUpFinish(AdminPrincipal p, String responseJson, Client c) {
        if (ipLocked(c.ip()) || adminLocked(p.adminUserId())) throw AdminException.tooManyAttempts();
        AssertionResult r = verify(p, responseJson, c, "step_up_failed");
        byte[] credId = r.getCredential().getCredentialId().getBytes();
        String nickname = useCredential(credId, r.getSignatureCount());
        sessions.markSteppedUp(p.sessionId(), credId);
        audit.record(p.adminUserId(), "step_up", c.ip(), c.userAgent(), Map.of("passkey", nickname));
    }

    private AssertionResult verify(AdminPrincipal p, String responseJson, Client c, String failAction) {
        String req = sessions.takeCeremony(p.sessionId(), AdminWebAuthn.ASSERTION);
        if (req == null || responseJson == null || responseJson.length() > 16_384) {
            failPasskey(p.adminUserId(), failAction, "no_ceremony", c);
            throw AdminException.signInFailed();
        }
        try {
            AssertionResult r = webauthn.finishAssertion(req, responseJson);
            if (!p.email().equals(r.getUsername())) throw new AdminWebAuthn.CeremonyFailed("other admin");
            return r;
        } catch (AdminWebAuthn.CeremonyFailed e) {
            failPasskey(p.adminUserId(), failAction, e.getMessage(), c);
            throw AdminException.signInFailed();
        }
    }

    private void failPasskey(UUID adminId, String action, String reason, Client c) {
        db.jdbc().update("INSERT INTO admin_login_attempts (admin_user_id, ip, step, succeeded) VALUES (?, ?, 'passkey', false)",
                adminId, c.ip());
        audit.record(adminId, action, c.ip(), c.userAgent(), Map.of("step", "passkey", "reason", reason));
        afterFailure(adminId, c);
    }

    private void fail(UUID adminId, String step, String reason, Client c) {
        db.jdbc().update("INSERT INTO admin_login_attempts (admin_user_id, ip, step, succeeded) VALUES (?, ?, ?, false)",
                adminId, c.ip(), step);
        Map<String, Object> d = new HashMap<>();
        d.put("step", step);
        d.put("reason", reason);
        audit.record(adminId, "login_failed", c.ip(), c.userAgent(), d);
        afterFailure(adminId, c);
    }

    /** The failure that reaches the limit records the lockout and emails every admin — exactly once per lock. */
    private void afterFailure(UUID adminId, Client c) {
        if (adminId != null && adminFailures(adminId) == MAX_FAILURES) {
            String email = db.jdbc().queryForObject("SELECT email FROM admin_users WHERE id = ?", String.class, adminId);
            audit.record(adminId, "lockout", c.ip(), c.userAgent(), Map.of("scope", "admin", "minutes", WINDOW_MINUTES));
            mailer.notifyAllAdmins("Sign-in locked", List.of(
                    "Admin " + email + " is locked for " + WINDOW_MINUTES + " minutes after " + MAX_FAILURES
                            + " failed sign-in attempts.", "Last attempt from IP: " + c.ip()));
        }
        if (ipFailures(c.ip()) == MAX_FAILURES) {
            audit.record(adminId, "lockout", c.ip(), c.userAgent(), Map.of("scope", "ip", "minutes", WINDOW_MINUTES));
            mailer.notifyAllAdmins("Sign-in locked for an IP", List.of(
                    "IP " + c.ip() + " is locked for " + WINDOW_MINUTES + " minutes after " + MAX_FAILURES
                            + " failed sign-in attempts."));
        }
    }

    boolean ipLocked(String ip) {
        return ipFailures(ip) >= MAX_FAILURES;
    }

    boolean adminLocked(UUID adminId) {
        return adminFailures(adminId) >= MAX_FAILURES;
    }

    private int ipFailures(String ip) {
        Integer n = db.jdbc().queryForObject("""
                SELECT count(*) FROM admin_login_attempts
                 WHERE ip = ? AND NOT succeeded AND created_at > now() - make_interval(mins => ?)""",
                Integer.class, ip, WINDOW_MINUTES);
        return n == null ? 0 : n;
    }

    private int adminFailures(UUID adminId) {
        Integer n = db.jdbc().queryForObject("""
                SELECT count(*) FROM admin_login_attempts a
                 WHERE a.admin_user_id = ? AND NOT a.succeeded
                   AND a.created_at > now() - make_interval(mins => ?)
                   AND a.created_at > COALESCE((SELECT max(s.created_at) FROM admin_login_attempts s
                                                 WHERE s.admin_user_id = a.admin_user_id AND s.succeeded
                                                   AND s.step = 'passkey'), '-infinity')""",
                Integer.class, adminId, WINDOW_MINUTES);
        return n == null ? 0 : n;
    }

    private String useCredential(byte[] credId, long signCount) {
        return db.jdbc().queryForObject("""
                UPDATE admin_webauthn_credentials SET sign_count = GREATEST(sign_count, ?), last_used_at = now()
                 WHERE credential_id = ? AND removed_at IS NULL RETURNING nickname""",
                String.class, signCount, credId);
    }

    int activePasskeys(UUID adminId) {
        Integer n = db.jdbc().queryForObject(
                "SELECT count(*) FROM admin_webauthn_credentials WHERE admin_user_id = ? AND removed_at IS NULL",
                Integer.class, adminId);
        return n == null ? 0 : n;
    }

    private AdminRow find(String email) {
        List<AdminRow> v = db.jdbc().query("""
                SELECT id, email, password_hash, webauthn_user_handle FROM admin_users
                 WHERE email = ? AND disabled_at IS NULL""",
                (rs, i) -> new AdminRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getBytes(4)), email);
        return v.isEmpty() ? null : v.get(0);
    }
}
