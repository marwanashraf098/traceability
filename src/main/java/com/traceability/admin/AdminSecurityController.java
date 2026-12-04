package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.admin.AdminLoginService.Client;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The admin's own passkeys, sessions and security events (Security + Audit log screens). */
@RestController
@RequestMapping(AdminEndpoints.BASE)
public class AdminSecurityController {

    private final AdminAccountService accounts;
    private final AdminSessions sessions;
    private final AdminAudit audit;
    private final AdminDb db;

    public AdminSecurityController(AdminAccountService accounts, AdminSessions sessions, AdminAudit audit,
                                   AdminDb db) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.audit = audit;
        this.db = db;
    }

    public record RegisterFinishBody(JsonNode credential, String nickname) {}

    @PostMapping(value = "/passkeys/register/options", produces = MediaType.APPLICATION_JSON_VALUE)
    public String registerOptions(@AuthenticationPrincipal AdminPrincipal p) {
        return accounts.registrationOptions(p);
    }

    @PostMapping("/passkeys/register/finish")
    public ResponseEntity<Map<String, Object>> registerFinish(@AuthenticationPrincipal AdminPrincipal p,
                                                              @RequestBody RegisterFinishBody body,
                                                              HttpServletRequest req) {
        String next = accounts.finishRegistration(p,
                body.credential() == null ? null : body.credential().toString(), body.nickname(),
                AdminAuthController.client(req));
        var ok = ResponseEntity.ok();
        if ("sign_in".equals(next)) ok.header(HttpHeaders.SET_COOKIE, sessions.clearCookie().toString());
        return ok.body(Map.of("next", next));
    }

    @GetMapping("/passkeys")
    public List<Map<String, Object>> passkeys(@AuthenticationPrincipal AdminPrincipal p) {
        return accounts.listPasskeys(p.adminUserId());
    }

    @DeleteMapping("/passkeys/{id}")
    public Map<String, Object> removePasskey(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID id,
                                             HttpServletRequest req) {
        accounts.removePasskey(p, id, AdminAuthController.client(req));
        return Map.of("ok", true);
    }

    @GetMapping("/sessions")
    public List<Map<String, Object>> sessions(@AuthenticationPrincipal AdminPrincipal p) {
        return sessions.listLive(p.adminUserId(), p.sessionId());
    }

    @PostMapping("/sessions/{id}/revoke")
    public ResponseEntity<Map<String, Object>> revoke(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID id,
                                                      HttpServletRequest req) {
        if (!sessions.revokeOwn(p.adminUserId(), id, "revoked_by_admin")) throw AdminException.notFound();
        Client c = AdminAuthController.client(req);
        audit.record(p.adminUserId(), "session_revoked", c.ip(), c.userAgent(),
                Map.of("session", id.toString(), "current", id.equals(p.sessionId())));
        var ok = ResponseEntity.ok();
        if (id.equals(p.sessionId())) ok.header(HttpHeaders.SET_COOKIE, sessions.clearCookie().toString());
        return ok.body(Map.of("ok", true));
    }

    @PostMapping("/sessions/revoke-all")
    public ResponseEntity<Map<String, Object>> revokeAll(@AuthenticationPrincipal AdminPrincipal p,
                                                         HttpServletRequest req) {
        int n = sessions.revokeAll(p.adminUserId(), "log_out_everywhere");
        Client c = AdminAuthController.client(req);
        audit.record(p.adminUserId(), "sessions_revoked_all", c.ip(), c.userAgent(), Map.of("sessions", n));
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, sessions.clearCookie().toString())
                .body(Map.of("revoked", n));
    }

    /** The current admin's own security events, newest first. */
    @GetMapping("/audit/mine")
    public List<Map<String, Object>> myEvents(@AuthenticationPrincipal AdminPrincipal p,
                                              @RequestParam(defaultValue = "100") int limit) {
        int n = Math.max(1, Math.min(limit, 200));
        return db.jdbc().query("""
                SELECT id, action, ip, user_agent, created_at, details::text AS details FROM admin_audit_log
                 WHERE admin_user_id = ? ORDER BY created_at DESC, id DESC LIMIT ?""",
                (rs, i) -> Map.<String, Object>of(
                        "id", rs.getObject("id", UUID.class),
                        "action", rs.getString("action"),
                        "ip", rs.getString("ip") == null ? "" : rs.getString("ip"),
                        "userAgent", rs.getString("user_agent") == null ? "" : rs.getString("user_agent"),
                        "at", AdminSessions.iso(rs.getTimestamp("created_at")),
                        "details", rs.getString("details")),
                p.adminUserId(), n);
    }
}
