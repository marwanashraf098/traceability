package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Test helper: admin requests on the admin host, cookies, the CLI and complete enroll / sign-in flows. */
final class AdminHttp {

    static final String HOST = "admin.traced.test";
    static final String ORIGIN = "https://" + HOST;
    static final String PEPPER = "test-pepper-0123456789-abcdefghijklmnopqrstuvwxyz";
    static final String DB_PASSWORD = "adminpw-test-0123456789";
    static final String PASSWORD = "correct horse battery staple";
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern LINK = Pattern.compile("https://" + Pattern.quote(HOST) + "/enroll#t=([A-Za-z0-9_-]{43})");

    final MockMvc mvc;
    final String jdbcUrl;

    AdminHttp(MockMvc mvc, String jdbcUrl) {
        this.mvc = mvc;
        this.jdbcUrl = jdbcUrl;
    }

    record Res(int status, JsonNode body, String raw, String setCookie) {
        String cookie() {
            if (setCookie == null) return null;
            Matcher m = Pattern.compile(AdminSessions.COOKIE + "=([^;]*)").matcher(setCookie);
            return m.find() ? m.group(1) : null;
        }
    }

    Res post(String path, Object body, String cookie, String ip) throws Exception {
        MockHttpServletRequestBuilder b = MockMvcRequestBuilders.post(path)
                .header("Host", HOST).header("Origin", ORIGIN).header(AdminHostFilter.CSRF_HEADER, "1")
                .header("User-Agent", "TestBrowser/1.0")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body instanceof String s ? s : JSON.writeValueAsString(body == null ? Map.of() : body));
        return run(b, cookie, ip);
    }

    Res get(String path, String cookie, String ip) throws Exception {
        return run(MockMvcRequestBuilders.get(path).header("Host", HOST).header("User-Agent", "TestBrowser/1.0"),
                cookie, ip);
    }

    Res delete(String path, String cookie, String ip) throws Exception {
        return run(MockMvcRequestBuilders.delete(path).header("Host", HOST).header("Origin", ORIGIN)
                .header(AdminHostFilter.CSRF_HEADER, "1").header("User-Agent", "TestBrowser/1.0"), cookie, ip);
    }

    Res run(MockHttpServletRequestBuilder b, String cookie, String ip) throws Exception {
        if (cookie != null) b.cookie(new Cookie(AdminSessions.COOKIE, cookie));
        String addr = ip == null ? "203.0.113.1" : ip;
        b.with(r -> {
            r.setRemoteAddr(addr);
            return r;
        });
        MvcResult r = mvc.perform(b).andReturn();
        String raw = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = null;
        if (raw.startsWith("{") || raw.startsWith("[")) body = JSON.readTree(raw);
        return new Res(r.getResponse().getStatus(), body, raw, r.getResponse().getHeader("Set-Cookie"));
    }

    // ── CLI ──────────────────────────────────────────────────────────────────────────────────────────────────────
    record Cli(int code, String out, String err) {
        String token() {
            Matcher m = LINK.matcher(out);
            assertThat(m.find()).as("enrollment link printed").isTrue();
            return m.group(1);
        }
    }

    Cli cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = AdminCli.run(args, Map.of(
                "ADMIN_DB_URL", jdbcUrl, "ADMIN_DB_USER", "traced_admin", "ADMIN_DB_PASSWORD", DB_PASSWORD,
                "ADMIN_SESSION_PEPPER", PEPPER, "ADMIN_HOST", HOST),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Cli(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    // ── Flows ────────────────────────────────────────────────────────────────────────────────────────────────────
    /** create-user → link → password → two passkeys. Returns the two authenticators. */
    List<SoftAuthenticator> enroll(String email, String ip) throws Exception {
        Cli c = cli("create-user", email);
        assertThat(c.code()).as(c.err()).isZero();
        return enrollWith(c.token(), ip, true);
    }

    List<SoftAuthenticator> enrollWith(String token, String ip, boolean setPassword) throws Exception {
        Res start = post("/admin-api/auth/enroll/start", Map.of("token", token), null, ip);
        assertThat(start.status()).as(start.raw()).isEqualTo(200);
        String cookie = start.cookie();
        if (setPassword) {
            Res pw = post("/admin-api/auth/enroll/password", Map.of("password", PASSWORD), cookie, ip);
            assertThat(pw.status()).as(pw.raw()).isEqualTo(200);
        }
        List<SoftAuthenticator> keys = new ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            SoftAuthenticator a = new SoftAuthenticator();
            String next = register(cookie, a, "Key " + i, ip);
            assertThat(next).isEqualTo(i == 1 ? "second_passkey" : "sign_in");
            keys.add(a);
        }
        return keys;
    }

    String register(String cookie, SoftAuthenticator a, String nickname, String ip) throws Exception {
        Res opt = post("/admin-api/passkeys/register/options", null, cookie, ip);
        assertThat(opt.status()).as(opt.raw()).isEqualTo(200);
        String credential = a.create(opt.raw(), ORIGIN);
        Res fin = post("/admin-api/passkeys/register/finish",
                "{\"credential\":" + credential + ",\"nickname\":" + JSON.writeValueAsString(nickname) + "}",
                cookie, ip);
        assertThat(fin.status()).as(fin.raw()).isEqualTo(200);
        return fin.body().get("next").asText();
    }

    /** Password + passkey. Returns the final response (its cookie is the signed-in session). */
    Res signIn(String email, SoftAuthenticator a, String ip) throws Exception {
        Res pw = post("/admin-api/auth/login/password", Map.of("email", email, "password", PASSWORD), null, ip);
        assertThat(pw.status()).as(pw.raw()).isEqualTo(200);
        return passkey(pw.cookie(), a, ORIGIN, ip);
    }

    Res passkey(String passwordCookie, SoftAuthenticator a, String origin, String ip) throws Exception {
        Res opt = post("/admin-api/auth/login/passkey/options", null, passwordCookie, ip);
        assertThat(opt.status()).as(opt.raw()).isEqualTo(200);
        return post("/admin-api/auth/login/passkey/finish", a.get(opt.raw(), origin), passwordCookie, ip);
    }

    Res stepUp(String cookie, SoftAuthenticator a, String ip) throws Exception {
        Res opt = post("/admin-api/auth/step-up/options", null, cookie, ip);
        assertThat(opt.status()).as(opt.raw()).isEqualTo(200);
        return post("/admin-api/auth/step-up/finish", a.get(opt.raw(), ORIGIN), cookie, ip);
    }
}
