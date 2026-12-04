package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.admin.AdminLoginService.Client;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/** Sign-in, step-up, enrollment entry, session info and logout. Stage rules: {@link AdminEndpoints}. */
@RestController
@RequestMapping(AdminEndpoints.BASE + "/auth")
public class AdminAuthController {

    private final AdminLoginService login;
    private final AdminAccountService accounts;
    private final AdminSessions sessions;
    private final AdminAudit audit;

    public AdminAuthController(AdminLoginService login, AdminAccountService accounts, AdminSessions sessions,
                               AdminAudit audit) {
        this.login = login;
        this.accounts = accounts;
        this.sessions = sessions;
        this.audit = audit;
    }

    public record PasswordBody(String email, String password) {}

    public record TokenBody(String token) {}

    public record NewPasswordBody(String password) {}

    @PostMapping("/login/password")
    public ResponseEntity<Map<String, Object>> password(@RequestBody PasswordBody body, HttpServletRequest req) {
        AdminLoginService.Started s = login.password(body.email(), body.password(), client(req));
        return withCookie(s.token(), Map.of("next", s.next()));
    }

    @PostMapping(value = "/login/passkey/options", produces = MediaType.APPLICATION_JSON_VALUE)
    public String passkeyOptions(@AuthenticationPrincipal AdminPrincipal p) {
        return login.passkeyOptions(p);
    }

    @PostMapping("/login/passkey/finish")
    public ResponseEntity<Map<String, Object>> passkeyFinish(@AuthenticationPrincipal AdminPrincipal p,
                                                             @RequestBody JsonNode credential,
                                                             HttpServletRequest req) {
        AdminLoginService.Started s = login.passkeyFinish(p, credential.toString(), client(req));
        return withCookie(s.token(), Map.of("next", s.next()));
    }

    @PostMapping(value = "/step-up/options", produces = MediaType.APPLICATION_JSON_VALUE)
    public String stepUpOptions(@AuthenticationPrincipal AdminPrincipal p) {
        return login.stepUpOptions(p);
    }

    @PostMapping("/step-up/finish")
    public Map<String, Object> stepUpFinish(@AuthenticationPrincipal AdminPrincipal p,
                                            @RequestBody JsonNode credential, HttpServletRequest req) {
        login.stepUpFinish(p, credential.toString(), client(req));
        return Map.of("steppedUpUntil", Instant.now().plus(AdminPrincipal.STEP_UP_WINDOW).toString());
    }

    @PostMapping("/enroll/start")
    public ResponseEntity<Map<String, Object>> enrollStart(@RequestBody TokenBody body, HttpServletRequest req) {
        AdminAccountService.EnrollStarted s = accounts.startEnrollment(body.token(), client(req));
        return withCookie(s.token(), Map.of("email", s.email(), "needsPassword", s.needsPassword()));
    }

    @PostMapping("/enroll/password")
    public Map<String, Object> enrollPassword(@AuthenticationPrincipal AdminPrincipal p,
                                              @RequestBody NewPasswordBody body, HttpServletRequest req) {
        accounts.setPassword(p, body.password(), client(req));
        return Map.of("next", "passkey");
    }

    @GetMapping("/session")
    public Map<String, Object> session(@AuthenticationPrincipal AdminPrincipal p) {
        return Map.of("email", p.email(), "stage", p.stage().db(),
                "steppedUp", p.steppedUp(Instant.now()));
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(@AuthenticationPrincipal AdminPrincipal p,
                                                      HttpServletRequest req) {
        sessions.revoke(p.sessionId(), "logout");
        Client c = client(req);
        audit.record(p.adminUserId(), "logout", c.ip(), c.userAgent(), Map.of());
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, sessions.clearCookie().toString())
                .body(Map.of("ok", true));
    }

    private ResponseEntity<Map<String, Object>> withCookie(String token, Map<String, Object> body) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, sessions.cookie(token).toString()).body(body);
    }

    public static Client client(HttpServletRequest req) {
        return new Client(req.getRemoteAddr(), req.getHeader("User-Agent"));
    }
}
