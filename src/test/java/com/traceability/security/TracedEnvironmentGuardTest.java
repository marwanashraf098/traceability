package com.traceability.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S0 (2026-11-29) — TRACED_ENVIRONMENT=production refuses to start on dev-default / blank / short secrets
 * and logs com.traceability at INFO; local (the default) still starts with every default.
 * The p / l / u tests run the post-processor on the REAL src/main/resources/application.yml (no OS env);
 * the st tests start a real SpringApplication (proves the META-INF/spring.factories registration).
 */
class TracedEnvironmentGuardTest {

    private static final Path MAIN_YML = Path.of("src/main/resources/application.yml");
    private static final String GOOD_JWT = "x".repeat(44);
    private static final String GOOD_SHOPIFY = "shpss_" + "a".repeat(32);

    private static final TracedEnvironmentPostProcessor EPP = new TracedEnvironmentPostProcessor();

    /** Super admin A1b — the five ADMIN_* settings production needs (no defaults). */
    private static final Map<String, Object> ADMIN_GOOD = Map.of(
            "traced.admin.host", "admin.tracedtech.com",
            "traced.admin.webauthn.origin", "https://admin.tracedtech.com",
            "traced.admin.webauthn.rp-id", "admin.tracedtech.com",
            "traced.admin.session-pepper", "p".repeat(48),
            "traced.admin.db.password", "d".repeat(32));
    private static final String[] ADMIN_GOOD_ARGS = ADMIN_GOOD.entrySet().stream()
            .map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);

    /** application.yml as the app sees it with no environment variables set, plus the given overrides. */
    private static StandardEnvironment env(Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        List<PropertySource<?>> yml = new YamlPropertySourceLoader().load("main-yml", new FileSystemResource(MAIN_YML));
        yml.forEach(env.getPropertySources()::addLast);
        env.getPropertySources().addFirst(new MapPropertySource("overrides", overrides));
        return env;
    }

    private static Map<String, Object> production(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        m.put("traced.environment", "production");
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static Map<String, Object> productionAllGood(Object... kv) {
        Map<String, Object> m = production("app.jwt.secret", GOOD_JWT, "shopify.client-secret", GOOD_SHOPIFY,
                "spring.datasource.password", "real-app-pw", "spring.flyway.password", "real-owner-pw");
        m.putAll(ADMIN_GOOD);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    // ── y: the guard's copies of the dev defaults are application.yml's ──────────────────────

    @Test
    void y1_devDefaultsMatchApplicationYml() throws Exception {
        String yml = Files.readString(MAIN_YML);
        assertThat(yml).contains("${JWT_SECRET:" + TracedEnvironmentPostProcessor.JWT_SECRET_DEFAULT + "}");
        assertThat(yml).contains("${SHOPIFY_CLIENT_SECRET:" + TracedEnvironmentPostProcessor.SHOPIFY_CLIENT_SECRET_DEFAULT + "}");
        assertThat(yml).contains("${APP_DB_PASSWORD:" + TracedEnvironmentPostProcessor.DB_PASSWORD_DEFAULT + "}");
        assertThat(yml).contains("${FLYWAY_DB_PASSWORD:" + TracedEnvironmentPostProcessor.DB_PASSWORD_DEFAULT + "}");
        assertThat(yml).contains("environment: ${TRACED_ENVIRONMENT:local}");
    }

    // ── p: production refuses ────────────────────────────────────────────────────────────────

    @Test
    void p1_productionWithEveryDefault_refusesNamingEachVariableNeverTheValue() throws Exception {
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(production()), null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("JWT_SECRET is the application.yml dev default")
            .hasMessageContaining("SHOPIFY_CLIENT_SECRET is the application.yml dev default")
            .hasMessageContaining("APP_DB_PASSWORD is the application.yml dev default")
            .hasMessageContaining("FLYWAY_DB_PASSWORD is the application.yml dev default")
            .satisfies(e -> assertThat(e.getMessage())
                .doesNotContain(TracedEnvironmentPostProcessor.JWT_SECRET_DEFAULT)
                .doesNotContain(TracedEnvironmentPostProcessor.SHOPIFY_CLIENT_SECRET_DEFAULT));
    }

    @Test
    void p2_jwtSecretBlank_or_short_refuses() throws Exception {
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood("app.jwt.secret", " ")), null))
            .hasMessageContaining("JWT_SECRET is not set")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("SHOPIFY_CLIENT_SECRET"));
        String shortJwt = "y".repeat(31);
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood("app.jwt.secret", shortJwt)), null))
            .hasMessageContaining("JWT_SECRET is shorter than 32 characters")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain(shortJwt));
        assertThatCode(() -> EPP.postProcessEnvironment(env(productionAllGood("app.jwt.secret", "y".repeat(32))), null))
            .doesNotThrowAnyException();
    }

    @Test
    void p3_shopifyClientSecretBlank_or_short_refuses() throws Exception {
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood("shopify.client-secret", "")), null))
            .hasMessageContaining("SHOPIFY_CLIENT_SECRET is not set")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("JWT_SECRET"));
        String shortSecret = "s".repeat(20);
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood("shopify.client-secret", shortSecret)), null))
            .hasMessageContaining("SHOPIFY_CLIENT_SECRET is shorter than 32 characters")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain(shortSecret));
    }

    @Test
    void p4_dbPasswords_defaultRefused_urlPasswordAccepted() throws Exception {
        assertThatThrownBy(() -> EPP.postProcessEnvironment(
                env(productionAllGood("spring.datasource.password", "postgres")), null))
            .hasMessageContaining("APP_DB_PASSWORD is the application.yml dev default")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("FLYWAY_DB_PASSWORD"));
        assertThatThrownBy(() -> EPP.postProcessEnvironment(
                env(productionAllGood("spring.flyway.password", "")), null))
            .hasMessageContaining("FLYWAY_DB_PASSWORD is not set");
        // The JDBC URL's own password (pgjdbc lets it override the pool's property) counts.
        assertThatCode(() -> EPP.postProcessEnvironment(env(productionAllGood(
                "spring.datasource.password", "postgres",
                "spring.datasource.url", "jdbc:postgresql://h:5432/postgres?user=app_user.x&password=realpw&sslmode=require",
                "spring.flyway.password", "postgres",
                "spring.flyway.url", "jdbc:postgresql://h:5432/postgres?password=ownerpw")), null))
            .doesNotThrowAnyException();
        // ...but not a URL carrying the dev default either.
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood(
                "spring.datasource.password", "postgres",
                "spring.datasource.url", "jdbc:postgresql://h:5432/postgres?password=postgres")), null))
            .hasMessageContaining("APP_DB_PASSWORD");
    }

    @Test
    void p5_productionAllGood_starts_andLogsAppAtInfo() throws Exception {
        StandardEnvironment e = env(productionAllGood());
        assertThat(e.getProperty("logging.level.com.traceability")).isEqualTo("DEBUG");
        EPP.postProcessEnvironment(e, null);
        assertThat(e.getProperty("logging.level.com.traceability")).isEqualTo("INFO");
        assertThat(e.getProperty("logging.level.org.flywaydb")).isEqualTo("INFO");
    }

    // ── a: Super admin A1b — the ADMIN_* settings (no defaults; required in production) ─────

    @Test
    void a1_productionWithoutAdminSettings_refusesNamingEachVariable() throws Exception {
        Map<String, Object> m = productionAllGood();
        ADMIN_GOOD.keySet().forEach(m::remove);
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(m), null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("ADMIN_HOST is not set")
            .hasMessageContaining("ADMIN_SESSION_PEPPER is not set")
            .hasMessageContaining("ADMIN_DB_PASSWORD is not set")
            .hasMessageContaining("ADMIN_WEBAUTHN_ORIGIN is not set")
            .hasMessageContaining("ADMIN_WEBAUTHN_RP_ID is not set");
    }

    @Test
    void a2_adminSettingsShapeChecked_neverTheValue() throws Exception {
        String shortPepper = "short-pepper-value";
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood(
                "traced.admin.session-pepper", shortPepper,
                "traced.admin.db.password", "tooshort",
                "traced.admin.webauthn.origin", "http://admin.tracedtech.com",
                "traced.admin.webauthn.rp-id", "evil.com")), null))
            .hasMessageContaining("ADMIN_SESSION_PEPPER is shorter than 32 characters")
            .hasMessageContaining("ADMIN_DB_PASSWORD is shorter than 20 characters")
            .hasMessageContaining("ADMIN_WEBAUTHN_ORIGIN must be https://<ADMIN_HOST>")
            .hasMessageContaining("ADMIN_WEBAUTHN_RP_ID must be ADMIN_HOST or a parent domain of it")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain(shortPepper).doesNotContain("tooshort"));
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(productionAllGood(
                "traced.admin.host", "https://admin.tracedtech.com")), null))
            .hasMessageContaining("ADMIN_HOST must be a lowercase host name");
        assertThatCode(() -> EPP.postProcessEnvironment(env(productionAllGood(
                "traced.admin.webauthn.rp-id", "tracedtech.com")), null)).doesNotThrowAnyException();
    }

    @Test
    void a3_applicationYmlHasNoAdminDefaults() throws Exception {
        String yml = Files.readString(MAIN_YML);
        for (String v : List.of("ADMIN_HOST", "ADMIN_SESSION_PEPPER", "ADMIN_WEBAUTHN_RP_ID", "ADMIN_WEBAUTHN_ORIGIN",
                "ADMIN_DB_PASSWORD")) {
            assertThat(yml).contains("${" + v + ":}");
        }
        StandardEnvironment local = env(Map.of());
        assertThat(com.traceability.admin.AdminSettings.from(local).enabled()).as("off locally when unset").isFalse();
    }

    // ── l: local (default) still starts with every default ───────────────────────────────────

    @Test
    void l1_unsetOrLocal_startsWithEveryDefault_andKeepsDebug() throws Exception {
        for (Map<String, Object> o : List.<Map<String, Object>>of(Map.of(), Map.of("traced.environment", "local"),
                Map.of("traced.environment", "LOCAL"))) {
            StandardEnvironment e = env(o);
            assertThatCode(() -> EPP.postProcessEnvironment(e, null)).doesNotThrowAnyException();
            assertThat(e.getProperty("logging.level.com.traceability")).isEqualTo("DEBUG");
            assertThat(e.getPropertySources().contains(TracedEnvironmentPostProcessor.LOG_SOURCE)).isFalse();
        }
    }

    @Test
    void u1_unknownValue_refuses_neverFallsBackToLocal() throws Exception {
        assertThatThrownBy(() -> EPP.postProcessEnvironment(env(Map.of("traced.environment", "prod")), null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("TRACED_ENVIRONMENT must be 'production' or 'local'");
    }

    // ── st: a real SpringApplication start (spring.factories registration + the logging system) ──

    @Configuration(proxyBeanMethods = false)
    static class Empty {}

    private static ConfigurableApplicationContext start(String... args) {
        return new SpringApplicationBuilder(Empty.class)
            .web(WebApplicationType.NONE)
            .registerShutdownHook(false)
            .run(args);
    }

    @Test
    void st1_production_withDevDefaultJwtSecret_refusesToStart() {
        assertThatThrownBy(() -> start("--traced.environment=production",
                "--app.jwt.secret=" + TracedEnvironmentPostProcessor.JWT_SECRET_DEFAULT,
                "--shopify.client-secret=" + GOOD_SHOPIFY,
                "--spring.datasource.password=a", "--spring.flyway.password=b"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("JWT_SECRET is the application.yml dev default");
    }

    @Test
    void st2_local_startsWithDefaults_appLoggerAtDebug() {
        try (ConfigurableApplicationContext ctx = start()) {
            assertThat(ctx.getEnvironment().getProperty("app.jwt.secret"))
                .isEqualTo(TracedEnvironmentPostProcessor.JWT_SECRET_DEFAULT);
            assertThat(appLevel()).isEqualTo(LogLevel.DEBUG);
        }
    }

    @Test
    void st3_production_allGood_starts_appLoggerAtInfo() {
        String[] args = java.util.stream.Stream.concat(java.util.stream.Stream.of("--traced.environment=production",
                "--app.jwt.secret=" + GOOD_JWT, "--shopify.client-secret=" + GOOD_SHOPIFY,
                "--spring.datasource.password=a", "--spring.flyway.password=b"), java.util.Arrays.stream(ADMIN_GOOD_ARGS))
                .toArray(String[]::new);
        try (ConfigurableApplicationContext ctx = start(args)) {
            assertThat(appLevel()).isEqualTo(LogLevel.INFO);
        }
    }

    private static LogLevel appLevel() {
        return LoggingSystem.get(TracedEnvironmentGuardTest.class.getClassLoader())
            .getLoggerConfiguration("com.traceability").getEffectiveLevel();
    }
}
