package com.traceability.admin;

import com.traceability.TestPostgres;
import com.traceability.identity.JwtService;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.notifications.EmailGateway;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Super admin A1b — the admin panel end to end (whole app, real admin chain, admin pool as traced_admin, software
 * passkeys through the real Yubico relying party).
 *
 * Host / chain
 *   h1 only ADMIN_HOST reaches the admin surface (API, shell, assets): any other Host → 404.
 *   h2 a write needs Origin = ADMIN_WEBAUTHN_ORIGIN AND X-Admin-CSRF: 1 → else 403.
 *   h3 a merchant JWT gets 401 on /admin-api (no session = no admin; the merchant filters don't run there).
 *   h4 the admin surface is never the merchant SPA: unknown admin paths are 404 on every host, never index.html.
 *   h5 the session cookie is __Host-traced_admin; Secure; HttpOnly; SameSite=Strict; Path=/.
 * Enrollment
 *   e1 CLI link → password → two passkeys → "sign in" (the enrollment session ends); every passkey added emails admins.
 *   e2 the link is single use. e3 an expired link is refused. e4 a link for an admin who has passkeys is refused.
 *   e5 the link does nothing on another host (still unused afterwards). e6 the link never reaches the logs.
 * Sign-in
 *   l1 password → passkey → signed in; a password-stage session can do nothing else; new browser → email.
 *   l2 a passkey assertion from another origin is refused (and counts as a failure).
 *   l3 one generic error for an unknown email and a wrong password.
 *   l4 5 failures → the admin is locked 15 min (even the right password), one lockout row + email; unlocked after.
 *   l5 5 failures from one IP → that IP gets 429, other IPs don't.
 *   l6 one passkey left → second_passkey stage: nothing but registering a second, then signed in.
 *   l7 no passkey → no sign-in.
 * Step-up / sessions / audit
 *   s1 adding / removing a passkey needs a passkey assertion within 5 minutes; 6 minutes old → 403; never below two.
 *   s2 30 min idle and the absolute expiry end a session; logout revokes it.
 *   s3 the sessions list; revoke one; "log out all my sessions".
 *   s4 the audit page lists only the caller's own events.
 * CLI
 *   c1 disable-user ends sessions and sign-in; reset-passkeys removes passkeys, voids old links, prints a new one.
 *   c2 usage / missing configuration.
 *
 * Revert checks (2026-12-03), each red then restored: host check removed from AdminHostFilter → h1 red; Origin check
 * removed → h2 red; used_at not set on start → e2 red; adminLocked check removed from password() → l4 red; step-up
 * window 5 → 60 min → s1 red (6-minute-old step-up accepted); the merchant JwtAuthenticationFilter added to the admin
 * chain with anyRequest().authenticated() → h3 red.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class AdminFlowHttpTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
            .withDatabaseName("traceability_test").withUsername("postgres").withPassword("postgres");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add(AdminSettings.HOST, () -> AdminHttp.HOST);
        r.add(AdminSettings.ORIGIN, () -> AdminHttp.ORIGIN);
        r.add(AdminSettings.RP_ID, () -> AdminHttp.HOST);
        r.add(AdminSettings.PEPPER, () -> AdminHttp.PEPPER);
        r.add(AdminSettings.DB_URL, POSTGRES::getJdbcUrl);
        r.add(AdminSettings.DB_PASSWORD, () -> AdminHttp.DB_PASSWORD);
    }

    @MockBean JobScheduler jobScheduler;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean EmailGateway emailGateway;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    AdminHttp http;

    @BeforeAll
    void enableAdminLogin() {
        // What ops does after V267: the migration leaves the role NOLOGIN.
        assertThat(jdbc.queryForObject("SELECT rolcanlogin FROM pg_roles WHERE rolname = 'traced_admin'",
                Boolean.class)).isFalse();
        jdbc.execute("ALTER ROLE traced_admin LOGIN PASSWORD '" + AdminHttp.DB_PASSWORD + "'");
        http = new AdminHttp(mvc, POSTGRES.getJdbcUrl());
    }

    private static String ip() {
        return "198.51.100." + (int) (Math.random() * 250 + 1) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    private static String email(String tag) {
        return tag + "-" + UUID.randomUUID().toString().substring(0, 8) + "@founders.test";
    }

    private UUID adminId(String email) {
        return jdbc.queryForObject("SELECT id FROM admin_users WHERE email = ?", UUID.class, email);
    }

    // ── Host / chain ────────────────────────────────────────────────────────────────────────────────────────────
    @Test
    void h1_onlyAdminHost() throws Exception {
        for (String host : List.of("app.tracedtech.com", "returns.tracedtech.com", "localhost", "admin.traced.test.evil.com")) {
            for (String path : List.of("/admin-api/auth/session", "/admin.html", "/admin-assets/fixture.js")) {
                int s = mvc.perform(MockMvcRequestBuilders.get(path).header("Host", host)).andReturn()
                        .getResponse().getStatus();
                assertThat(s).as(host + path).isEqualTo(404);
            }
            int s = mvc.perform(MockMvcRequestBuilders.post("/admin-api/auth/login/password").header("Host", host)
                    .header("Origin", AdminHttp.ORIGIN).header(AdminHostFilter.CSRF_HEADER, "1")
                    .contentType("application/json").content("{}")).andReturn().getResponse().getStatus();
            assertThat(s).as(host + " login").isEqualTo(404);
        }
        assertThat(http.get("/admin-api/auth/session", null, ip()).status()).isEqualTo(401);
        AdminHttp.Res shell = http.get("/admin.html", null, ip());
        assertThat(shell.status()).isEqualTo(200);
        assertThat(shell.raw()).contains("ADMIN_SHELL_FIXTURE");
        AdminHttp.Res asset = http.get("/admin-assets/fixture.js", null, ip());
        assertThat(asset.status()).isEqualTo(200);
        assertThat(asset.raw()).contains("ADMIN_ASSET_FIXTURE");
        assertThat(http.get("/admin-assets/..%2Fadmin.html", null, ip()).status()).isIn(400, 404);
    }

    @Test
    void h2_writesNeedOriginAndHeader() throws Exception {
        String body = "{\"email\":\"nobody@founders.test\",\"password\":\"x\"}";
        var base = MockMvcRequestBuilders.post("/admin-api/auth/login/password").header("Host", AdminHttp.HOST)
                .contentType("application/json").content(body);
        assertThat(http.run(base, null, ip()).status()).as("no Origin, no header").isEqualTo(403);
        assertThat(http.run(MockMvcRequestBuilders.post("/admin-api/auth/login/password").header("Host", AdminHttp.HOST)
                .header("Origin", "https://app.tracedtech.com").header(AdminHostFilter.CSRF_HEADER, "1")
                .contentType("application/json").content(body), null, ip()).status()).as("wrong Origin").isEqualTo(403);
        assertThat(http.run(MockMvcRequestBuilders.post("/admin-api/auth/login/password").header("Host", AdminHttp.HOST)
                .header("Origin", AdminHttp.ORIGIN).contentType("application/json").content(body), null, ip())
                .status()).as("no X-Admin-CSRF").isEqualTo(403);
        AdminHttp.Res ok = http.post("/admin-api/auth/login/password", body, null, ip());
        assertThat(ok.status()).as("both present → reaches the login (wrong credentials)").isEqualTo(401);
        assertThat(ok.body().get("code").asText()).isEqualTo("SIGN_IN_FAILED");
    }

    @Test
    void h3_merchantJwtGets401() throws Exception {
        UUID tenant = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Admin h3 tenant')", tenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) "
                + "VALUES (?, ?, 'Owner', ?, 'x', 'owner')", user, tenant, email("h3-owner"));
        String bearer = "Bearer " + jwt.issueAccessToken(user, tenant, "owner");
        for (String path : List.of("/admin-api/auth/session", "/admin-api/passkeys", "/admin-api/sessions",
                "/admin-api/audit/mine")) {
            int s = mvc.perform(MockMvcRequestBuilders.get(path).header("Host", AdminHttp.HOST)
                    .header("Authorization", bearer)).andReturn().getResponse().getStatus();
            assertThat(s).as(path).isEqualTo(401);
        }
        int s = mvc.perform(MockMvcRequestBuilders.post("/admin-api/sessions/revoke-all").header("Host", AdminHttp.HOST)
                .header("Origin", AdminHttp.ORIGIN).header(AdminHostFilter.CSRF_HEADER, "1")
                .header("Authorization", bearer)).andReturn().getResponse().getStatus();
        assertThat(s).isEqualTo(401);
    }

    @Test
    void h4_neverTheMerchantSpa() throws Exception {
        for (String host : List.of("app.tracedtech.com", "localhost")) {
            for (String path : List.of("/admin-api", "/admin-api/", "/admin-api/x", "/admin-api/x/y", "/admin-assets",
                    "/admin-assets/x", "/admin.html")) {
                var res = mvc.perform(MockMvcRequestBuilders.get(path).header("Host", host)).andReturn().getResponse();
                assertThat(res.getStatus()).as(host + path).isEqualTo(404);
                assertThat(res.getContentAsString()).as(host + path).doesNotContain("<html").doesNotContain("<!doctype");
            }
        }
        String e = email("h4");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String cookie = http.signIn(e, keys.get(0), ip()).cookie();
        for (String path : List.of("/admin-api/does-not-exist", "/admin-api/x/y/z")) {
            AdminHttp.Res r = http.get(path, cookie, ip());
            assertThat(r.status()).as(path).isEqualTo(404);
            assertThat(r.raw()).doesNotContain("<html");
        }
    }

    @Test
    void h5_cookieFlags() throws Exception {
        String e = email("h5");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        AdminHttp.Res r = http.signIn(e, keys.get(0), ip());
        assertThat(r.setCookie()).startsWith(AdminSessions.COOKIE + "=").contains("Path=/").contains("Secure")
                .contains("HttpOnly").contains("SameSite=Strict").doesNotContain("Domain=");
        assertThat(r.cookie()).matches("[A-Za-z0-9_-]{43}");
        // Only the peppered hash is stored.
        Integer plain = jdbc.queryForObject("SELECT count(*) FROM admin_sessions WHERE token_hash = convert_to(?, 'UTF8')",
                Integer.class, r.cookie());
        assertThat(plain).isZero();
        Integer hashed = jdbc.queryForObject("SELECT count(*) FROM admin_sessions WHERE token_hash = ?", Integer.class,
                (Object) AdminTokens.hash(AdminHttp.PEPPER, AdminTokens.SESSION, r.cookie()));
        assertThat(hashed).isEqualTo(1);
    }

    // ── Enrollment ──────────────────────────────────────────────────────────────────────────────────────────────
    @Test
    void e1_enrollmentFlow() throws Exception {
        String e = email("e1");
        AdminHttp.Cli c = http.cli("create-user", e);
        assertThat(c.code()).isZero();
        String ip = ip();
        AdminHttp.Res start = http.post("/admin-api/auth/enroll/start", Map.of("token", c.token()), null, ip);
        assertThat(start.status()).isEqualTo(200);
        assertThat(start.body().get("needsPassword").asBoolean()).isTrue();
        String cookie = start.cookie();
        // Password first.
        AdminHttp.Res early = http.post("/admin-api/passkeys/register/options", null, cookie, ip);
        assertThat(early.status()).isEqualTo(409);
        assertThat(early.body().get("code").asText()).isEqualTo("PASSWORD_FIRST");
        assertThat(http.post("/admin-api/auth/enroll/password", Map.of("password", "short"), cookie, ip).status())
                .isEqualTo(400);
        assertThat(http.post("/admin-api/auth/enroll/password", Map.of("password", AdminHttp.PASSWORD), cookie, ip)
                .status()).isEqualTo(200);
        assertThat(http.post("/admin-api/auth/enroll/password", Map.of("password", AdminHttp.PASSWORD), cookie, ip)
                .status()).as("set once").isEqualTo(409);
        // An enrolling session reaches nothing else.
        assertThat(http.get("/admin-api/passkeys", cookie, ip).status()).isEqualTo(403);

        assertThat(http.register(cookie, new SoftAuthenticator(), "Laptop", ip)).isEqualTo("second_passkey");
        assertThat(http.register(cookie, new SoftAuthenticator(), "YubiKey", ip)).isEqualTo("sign_in");
        assertThat(http.get("/admin-api/auth/session", cookie, ip).status()).as("enrollment session ended")
                .isEqualTo(401);

        verify(emailGateway, timeout(5000).atLeast(2)).send(eq(e), contains("Passkey added"), anyString());
        List<String> actions = jdbc.queryForList(
                "SELECT action FROM admin_audit_log WHERE admin_user_id = ? ORDER BY created_at, id", String.class,
                adminId(e));
        assertThat(actions).containsSubsequence("cli_create_user", "enrollment_started", "password_set",
                "passkey_added", "passkey_added", "enrollment_completed");
    }

    @Test
    void e2_linkSingleUse() throws Exception {
        AdminHttp.Cli c = http.cli("create-user", email("e2"));
        assertThat(http.post("/admin-api/auth/enroll/start", Map.of("token", c.token()), null, ip()).status())
                .isEqualTo(200);
        AdminHttp.Res again = http.post("/admin-api/auth/enroll/start", Map.of("token", c.token()), null, ip());
        assertThat(again.status()).isEqualTo(400);
        assertThat(again.body().get("code").asText()).isEqualTo("ENROLLMENT_LINK_INVALID");
    }

    @Test
    void e3_expiredLink() throws Exception {
        String e = email("e3");
        AdminHttp.Cli c = http.cli("create-user", e);
        jdbc.update("""
                UPDATE admin_enrollment_tokens SET created_at = now() - interval '20 minutes',
                       expires_at = now() - interval '5 minutes' WHERE admin_user_id = ?""", adminId(e));
        assertThat(http.post("/admin-api/auth/enroll/start", Map.of("token", c.token()), null, ip()).status())
                .isEqualTo(400);
    }

    @Test
    void e4_linkRefusedWhenPasskeysExist() throws Exception {
        String e = email("e4");
        http.enroll(e, ip());
        String token = AdminTokens.newToken();
        jdbc.update("INSERT INTO admin_enrollment_tokens (token_hash, admin_user_id, expires_at) "
                + "VALUES (?, ?, now() + interval '10 minutes')",
                AdminTokens.hash(AdminHttp.PEPPER, AdminTokens.ENROLLMENT, token), adminId(e));
        assertThat(http.post("/admin-api/auth/enroll/start", Map.of("token", token), null, ip()).status())
                .isEqualTo(400);
    }

    @Test
    void e5_linkOnlyOnAdminHost() throws Exception {
        String e = email("e5");
        AdminHttp.Cli c = http.cli("create-user", e);
        int s = mvc.perform(MockMvcRequestBuilders.post("/admin-api/auth/enroll/start").header("Host", "app.tracedtech.com")
                .header("Origin", AdminHttp.ORIGIN).header(AdminHostFilter.CSRF_HEADER, "1")
                .contentType("application/json").content("{\"token\":\"" + c.token() + "\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(s).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT used_at IS NULL FROM admin_enrollment_tokens WHERE admin_user_id = ?",
                Boolean.class, adminId(e))).isTrue();
    }

    @Test
    void e6_linkNeverLogged(CapturedOutput output) throws Exception {
        String e = email("e6");
        AdminHttp.Cli c = http.cli("create-user", e);
        String token = c.token();
        http.enrollWith(token, ip(), true);
        assertThat(c.err()).doesNotContain(token);
        assertThat(output.getAll()).doesNotContain(token);
    }

    // ── Sign-in ─────────────────────────────────────────────────────────────────────────────────────────────────
    @Test
    void l1_signIn() throws Exception {
        String e = email("l1");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String ip = ip();
        AdminHttp.Res pw = http.post("/admin-api/auth/login/password", Map.of("email", e, "password", AdminHttp.PASSWORD),
                null, ip);
        assertThat(pw.status()).isEqualTo(200);
        assertThat(pw.body().get("next").asText()).isEqualTo("passkey");
        String half = pw.cookie();
        assertThat(http.get("/admin-api/passkeys", half, ip).status()).as("password stage only").isEqualTo(403);
        assertThat(http.get("/admin-api/auth/session", half, ip).body().get("stage").asText()).isEqualTo("password");

        AdminHttp.Res done = http.passkey(half, keys.get(1), AdminHttp.ORIGIN, ip);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(done.body().get("next").asText()).isEqualTo("done");
        String full = done.cookie();
        assertThat(http.get("/admin-api/auth/session", full, ip).body().get("stage").asText()).isEqualTo("full");
        assertThat(http.get("/admin-api/passkeys", full, ip).status()).isEqualTo(200);
        assertThat(http.get("/admin-api/auth/session", half, ip).status()).as("half session replaced").isEqualTo(401);
        verify(emailGateway, timeout(5000).atLeastOnce()).send(eq(e), contains("New sign-in"), anyString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_audit_log WHERE admin_user_id = ? AND action = 'login_succeeded'",
                Integer.class, adminId(e))).isEqualTo(1);
    }

    @Test
    void l2_wrongOriginAssertionRefused() throws Exception {
        String e = email("l2");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String ip = ip();
        AdminHttp.Res pw = http.post("/admin-api/auth/login/password", Map.of("email", e, "password", AdminHttp.PASSWORD),
                null, ip);
        AdminHttp.Res r = http.passkey(pw.cookie(), keys.get(0), "https://evil.example", ip);
        assertThat(r.status()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_login_attempts WHERE admin_user_id = ? "
                + "AND step = 'passkey' AND NOT succeeded", Integer.class, adminId(e))).isEqualTo(1);
        // A replay of the same ceremony is gone (single use).
        AdminHttp.Res replay = http.post("/admin-api/auth/login/passkey/finish", "{}", pw.cookie(), ip);
        assertThat(replay.status()).isEqualTo(401);
    }

    @Test
    void l3_genericErrors() throws Exception {
        String e = email("l3");
        http.enroll(e, ip());
        AdminHttp.Res unknown = http.post("/admin-api/auth/login/password",
                Map.of("email", email("nobody"), "password", AdminHttp.PASSWORD), null, ip());
        AdminHttp.Res wrong = http.post("/admin-api/auth/login/password",
                Map.of("email", e, "password", "wrong password here"), null, ip());
        assertThat(unknown.status()).isEqualTo(wrong.status()).isEqualTo(401);
        assertThat(unknown.raw()).isEqualTo(wrong.raw());
    }

    @Test
    void l4_adminLockout() throws Exception {
        String e = email("l4");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        for (int i = 0; i < AdminLoginService.MAX_FAILURES; i++) {
            assertThat(http.post("/admin-api/auth/login/password", Map.of("email", e, "password", "nope nope nope"),
                    null, ip()).status()).isEqualTo(401);
        }
        AdminHttp.Res locked = http.post("/admin-api/auth/login/password",
                Map.of("email", e, "password", AdminHttp.PASSWORD), null, ip());
        assertThat(locked.status()).as("right password, locked").isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_audit_log WHERE admin_user_id = ? AND action = 'lockout'",
                Integer.class, adminId(e))).isEqualTo(1);
        verify(emailGateway, timeout(5000).atLeastOnce()).send(eq(e), contains("Sign-in locked"), anyString());
        // 15 minutes later.
        jdbc.update("UPDATE admin_login_attempts SET created_at = created_at - interval '16 minutes' WHERE admin_user_id = ?",
                adminId(e));
        assertThat(http.signIn(e, keys.get(0), ip()).status()).isEqualTo(200);
    }

    @Test
    void l5_ipLockout() throws Exception {
        String e = email("l5");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String bad = ip();
        for (int i = 0; i < AdminLoginService.MAX_FAILURES; i++) {
            http.post("/admin-api/auth/login/password", Map.of("email", email("ghost"), "password", "x"), null, bad);
        }
        AdminHttp.Res r = http.post("/admin-api/auth/login/password", Map.of("email", e, "password", AdminHttp.PASSWORD),
                null, bad);
        assertThat(r.status()).isEqualTo(429);
        assertThat(http.post("/admin-api/auth/enroll/start", Map.of("token", AdminTokens.newToken()), null, bad).status())
                .isEqualTo(429);
        assertThat(http.signIn(e, keys.get(0), ip()).status()).as("another IP").isEqualTo(200);
    }

    @Test
    void l6_secondPasskeyStage() throws Exception {
        String e = email("l6");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        jdbc.update("UPDATE admin_webauthn_credentials SET removed_at = now() WHERE credential_id = ?",
                (Object) keys.get(1).credentialId);
        String ip = ip();
        AdminHttp.Res r = http.signIn(e, keys.get(0), ip);
        assertThat(r.body().get("next").asText()).isEqualTo("second_passkey");
        String cookie = r.cookie();
        assertThat(http.get("/admin-api/passkeys", cookie, ip).status()).isEqualTo(403);
        assertThat(http.get("/admin-api/sessions", cookie, ip).status()).isEqualTo(403);
        assertThat(http.register(cookie, new SoftAuthenticator(), "Backup", ip)).isEqualTo("done");
        assertThat(http.get("/admin-api/passkeys", cookie, ip).status()).isEqualTo(200);
    }

    @Test
    void l7_noPasskeyNoSignIn() throws Exception {
        String e = email("l7");
        AdminHttp.Cli c = http.cli("create-user", e);
        AdminHttp.Res start = http.post("/admin-api/auth/enroll/start", Map.of("token", c.token()), null, ip());
        http.post("/admin-api/auth/enroll/password", Map.of("password", AdminHttp.PASSWORD), start.cookie(), ip());
        assertThat(http.post("/admin-api/auth/login/password", Map.of("email", e, "password", AdminHttp.PASSWORD),
                null, ip()).status()).isEqualTo(401);
    }

    // ── Step-up / sessions / audit ──────────────────────────────────────────────────────────────────────────────
    @Test
    void s1_stepUp() throws Exception {
        String e = email("s1");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String ip = ip();
        String cookie = http.signIn(e, keys.get(0), ip).cookie();
        // Fresh from the sign-in: a third passkey may be added.
        SoftAuthenticator third = new SoftAuthenticator();
        assertThat(http.register(cookie, third, "Phone", ip)).isEqualTo("done");
        UUID thirdId = jdbc.queryForObject("SELECT id FROM admin_webauthn_credentials WHERE credential_id = ?",
                UUID.class, (Object) third.credentialId);

        jdbc.update("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_user_id = ? "
                + "AND revoked_at IS NULL", adminId(e));
        AdminHttp.Res refused = http.delete("/admin-api/passkeys/" + thirdId, cookie, ip);
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("code").asText()).isEqualTo("STEP_UP_REQUIRED");
        assertThat(http.post("/admin-api/passkeys/register/options", null, cookie, ip).status()).isEqualTo(403);

        assertThat(http.stepUp(cookie, keys.get(1), ip).status()).isEqualTo(200);
        assertThat(http.delete("/admin-api/passkeys/" + thirdId, cookie, ip).status()).isEqualTo(200);
        verify(emailGateway, timeout(5000).atLeastOnce()).send(eq(e), contains("Passkey removed"), anyString());

        UUID secondId = jdbc.queryForObject("SELECT id FROM admin_webauthn_credentials WHERE credential_id = ?",
                UUID.class, (Object) keys.get(1).credentialId);
        AdminHttp.Res last = http.delete("/admin-api/passkeys/" + secondId, cookie, ip);
        assertThat(last.status()).isEqualTo(409);
        assertThat(last.body().get("code").asText()).isEqualTo("LAST_PASSKEYS");
    }

    @Test
    void s2_sessionEnds() throws Exception {
        String e = email("s2");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String ip = ip();
        String a = http.signIn(e, keys.get(0), ip).cookie();
        jdbc.update("UPDATE admin_sessions SET last_seen_at = now() - interval '31 minutes' WHERE token_hash = ?",
                (Object) AdminTokens.hash(AdminHttp.PEPPER, AdminTokens.SESSION, a));
        assertThat(http.get("/admin-api/auth/session", a, ip).status()).as("idle").isEqualTo(401);

        String b = http.signIn(e, keys.get(0), ip).cookie();
        jdbc.update("UPDATE admin_sessions SET absolute_expires_at = now() - interval '1 second' WHERE token_hash = ?",
                (Object) AdminTokens.hash(AdminHttp.PEPPER, AdminTokens.SESSION, b));
        assertThat(http.get("/admin-api/auth/session", b, ip).status()).as("absolute").isEqualTo(401);

        String c = http.signIn(e, keys.get(0), ip).cookie();
        AdminHttp.Res out = http.post("/admin-api/auth/logout", null, c, ip);
        assertThat(out.status()).isEqualTo(200);
        assertThat(out.setCookie()).contains("Max-Age=0");
        assertThat(http.get("/admin-api/auth/session", c, ip).status()).isEqualTo(401);
    }

    @Test
    void s3_sessionsListAndRevoke() throws Exception {
        String e = email("s3");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String ip = ip();
        String one = http.signIn(e, keys.get(0), ip).cookie();
        String two = http.signIn(e, keys.get(1), ip).cookie();
        AdminHttp.Res list = http.get("/admin-api/sessions", two, ip);
        assertThat(list.body()).hasSize(2);
        String otherId = null;
        for (var s : list.body()) if (!s.get("current").asBoolean()) otherId = s.get("id").asText();
        assertThat(http.post("/admin-api/sessions/" + otherId + "/revoke", null, two, ip).status()).isEqualTo(200);
        assertThat(http.get("/admin-api/auth/session", one, ip).status()).isEqualTo(401);
        assertThat(http.post("/admin-api/sessions/" + UUID.randomUUID() + "/revoke", null, two, ip).status())
                .isEqualTo(404);
        String three = http.signIn(e, keys.get(0), ip).cookie();
        assertThat(http.post("/admin-api/sessions/revoke-all", null, two, ip).body().get("revoked").asInt()).isEqualTo(2);
        assertThat(http.get("/admin-api/auth/session", two, ip).status()).isEqualTo(401);
        assertThat(http.get("/admin-api/auth/session", three, ip).status()).isEqualTo(401);
    }

    @Test
    void s4_auditOnlyOwnEvents() throws Exception {
        String a = email("s4a");
        String b = email("s4b");
        List<SoftAuthenticator> ka = http.enroll(a, ip());
        http.enroll(b, ip());
        String cookie = http.signIn(a, ka.get(0), ip()).cookie();
        AdminHttp.Res r = http.get("/admin-api/audit/mine", cookie, ip());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().size()).isPositive();
        Integer foreign = jdbc.queryForObject("SELECT count(*) FROM admin_audit_log WHERE admin_user_id = ?",
                Integer.class, adminId(b));
        assertThat(foreign).isPositive();
        for (var ev : r.body()) {
            UUID id = UUID.fromString(ev.get("id").asText());
            assertThat(jdbc.queryForObject("SELECT admin_user_id FROM admin_audit_log WHERE id = ?", UUID.class, id))
                    .isEqualTo(adminId(a));
        }
    }

    // ── CLI ─────────────────────────────────────────────────────────────────────────────────────────────────────
    @Test
    void c1_disableAndResetPasskeys() throws Exception {
        String e = email("c1");
        List<SoftAuthenticator> keys = http.enroll(e, ip());
        String ip = ip();
        String cookie = http.signIn(e, keys.get(0), ip).cookie();

        AdminHttp.Cli reset = http.cli("reset-passkeys", e);
        assertThat(reset.code()).isZero();
        assertThat(http.get("/admin-api/auth/session", cookie, ip).status()).as("sessions ended").isEqualTo(401);
        assertThat(http.post("/admin-api/auth/login/password", Map.of("email", e, "password", AdminHttp.PASSWORD), null,
                ip()).status()).as("no passkeys → no sign-in").isEqualTo(401);
        AdminHttp.Cli again = http.cli("reset-passkeys", e);
        assertThat(http.post("/admin-api/auth/enroll/start", Map.of("token", reset.token()), null, ip()).status())
                .as("an earlier unused link is void").isEqualTo(400);
        List<SoftAuthenticator> fresh = http.enrollWith(again.token(), ip(), false);
        assertThat(http.signIn(e, fresh.get(0), ip()).status()).isEqualTo(200);

        AdminHttp.Cli listed = http.cli("list-users");
        assertThat(listed.out()).contains(e);
        assertThat(http.cli("disable-user", e).code()).isZero();
        assertThat(http.post("/admin-api/auth/login/password", Map.of("email", e, "password", AdminHttp.PASSWORD), null,
                ip()).status()).isEqualTo(401);
        assertThat(http.cli("list-users").out()).containsPattern(java.util.regex.Pattern.quote(e) + "\\s+founder\\s+disabled");
        assertThat(http.cli("create-user", e).code()).as("duplicate").isEqualTo(1);
    }

    @Test
    void c2_usage() {
        assertThat(http.cli().code()).isEqualTo(2);
        assertThat(http.cli("drop-database").code()).isEqualTo(2);
        assertThat(http.cli("create-user").code()).isEqualTo(2);
        assertThat(AdminCli.run(new String[] {"list-users"}, Map.of(), new java.io.PrintStream(
                java.io.OutputStream.nullOutputStream()), new java.io.PrintStream(java.io.OutputStream.nullOutputStream())))
                .isEqualTo(1);
    }
}
