package com.traceability;

import com.traceability.identity.model.AccessTokenResponse;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Returns portal title (V281, ClickUp 123ru7v3z61, slice 1) — PUT /tenant/portal-settings titleEn / titleAr (absent =
 * keep, "" = clear, cleaned to one line of plain text, ≤ 60 characters, 400 TITLE_FORMAT / TITLE_LENGTH changing
 * nothing) and the public config's titleEn / titleAr keys, present only when set. Over HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalTitleTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate     jdbc;
    @Autowired PasswordEncoder  passwordEncoder;

    UUID a, b;
    String ownerA, managerA;

    @BeforeAll
    void setup() {
        a = tenant("Snouts Store", "snouts-t1");
        b = tenant("Jumi Store", "jumi-t1");
        ownerA   = login(user(a, "owner"));
        managerA = login(user(a, "manager"));
    }

    @AfterEach
    void reset() {
        jdbc.update("UPDATE tenants SET portal_title_en = NULL, portal_title_ar = NULL WHERE id IN (?, ?)", a, b);
    }

    @Test
    void t1_saveCleanKeepClear() {
        ResponseEntity<Map> r = put(settings(Map.of("titleEn", "  Returns  &\u00a0 exchanges ", "titleAr", "الإرجاع والاستبدال")), managerA);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("titleEn", "Returns & exchanges").containsEntry("titleAr", "الإرجاع والاستبدال");

        // Absent = keep.
        assertThat(put(settings(Map.of()), ownerA).getBody())
            .containsEntry("titleEn", "Returns & exchanges").containsEntry("titleAr", "الإرجاع والاستبدال");

        // "" (or only spaces) = clear one language, the other kept.
        ResponseEntity<Map> cleared = put(settings(Map.of("titleEn", "   ")), ownerA);
        assertThat(cleared.getBody()).containsEntry("titleEn", null).containsEntry("titleAr", "الإرجاع والاستبدال");
        assertThat(jdbc.queryForObject("SELECT portal_title_en IS NULL FROM tenants WHERE id = ?", Boolean.class, a)).isTrue();

        // Exactly 60 characters (code points) is fine; an Arabic joiner is kept.
        String sixty = "ا".repeat(59) + "\u200c";
        assertThat(put(settings(Map.of("titleAr", sixty)), ownerA).getBody()).containsEntry("titleAr", sixty);
    }

    @Test
    void t2_badTitle_400_changesNothing() {
        put(settings(Map.of("titleEn", "Keep me")), ownerA);
        String before = jdbc.queryForObject("SELECT to_jsonb(t)::text FROM tenants t WHERE id = ?", String.class, a);
        record Case(String field, String value, String code) {}
        for (Case c : List.of(
                new Case("titleEn", "Line one\nline two", "TITLE_FORMAT"),
                new Case("titleEn", "Tab\there", "TITLE_FORMAT"),
                new Case("titleAr", "\u202eمرحبا", "TITLE_FORMAT"),
                new Case("titleEn", "x\u2028y", "TITLE_FORMAT"),
                new Case("titleEn", "x".repeat(61), "TITLE_LENGTH"),
                new Case("titleAr", "ا".repeat(61), "TITLE_LENGTH"))) {
            Map<String, Object> body = new HashMap<>(settings(Map.of(c.field(), c.value())));
            body.put("policyText", "changed");   // nothing in the request is stored
            ResponseEntity<Map> r = put(body, ownerA);
            assertThat(r.getStatusCode()).as(c.value()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(r.getBody()).containsEntry("field", c.field()).containsEntry("error", c.code());
        }
        assertThat(jdbc.queryForObject("SELECT to_jsonb(t)::text FROM tenants t WHERE id = ?", String.class, a)).isEqualTo(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void t3_publicConfig_keysOnlyWhenSet_perTenant() {
        Map<String, Object> none = (Map<String, Object>) rest.getForEntity(base() + "/api/v1/portal/snouts-t1/config", Map.class).getBody();
        assertThat(none).doesNotContainKeys("titleEn", "titleAr");

        put(settings(Map.of("titleEn", "Swap your size", "titleAr", "")), ownerA);
        Map<String, Object> en = (Map<String, Object>) rest.getForEntity(base() + "/api/v1/portal/snouts-t1/config", Map.class).getBody();
        assertThat(en).containsEntry("titleEn", "Swap your size").doesNotContainKey("titleAr");
        // The other store is untouched.
        assertThat((Map<String, Object>) rest.getForEntity(base() + "/api/v1/portal/jumi-t1/config", Map.class).getBody())
            .doesNotContainKeys("titleEn", "titleAr");
    }

    @Test
    void t4_dbCheck_refusesOver60_evenForTheOwner() {
        Assertions.assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
            jdbc.update("UPDATE tenants SET portal_title_en = ? WHERE id = ?", "x".repeat(61), b));
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static Map<String, Object> settings(Map<String, Object> extra) {
        Map<String, Object> m = new HashMap<>();
        m.put("slug", "snouts-t1");
        m.put("enabled", true);
        m.put("autoApprove", false);
        m.put("returnWindowDays", 30);
        m.putAll(extra);
        return m;
    }

    private UUID tenant(String name, String slug) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, portal_slug, portal_enabled) VALUES (?, ?, ?, true)", id, name, slug);
        return id;
    }

    private UUID user(UUID tenant, String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) VALUES (?, ?, ?, ?, ?, ?::user_role, true)",
            id, tenant, role, role + "-" + id + "@test.local", passwordEncoder.encode("pass123"), role);
        return id;
    }

    private String base() { return "http://localhost:" + port; }

    private String login(UUID userId) {
        String email = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<AccessTokenResponse> resp = rest.postForEntity(base() + "/api/v1/auth/login",
            new HttpEntity<>(Map.of("email", email, "password", "pass123"), h), AccessTokenResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return resp.getBody().accessToken();
    }

    private ResponseEntity<Map> put(Object body, String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(base() + "/api/v1/tenant/portal-settings", HttpMethod.PUT, new HttpEntity<>(body, h), Map.class);
    }
}
