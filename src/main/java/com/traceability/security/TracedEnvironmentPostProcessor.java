package com.traceability.security;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code TRACED_ENVIRONMENT} ({@code traced.environment}) — {@code production} or {@code local} (the default).
 * Runs after application.yml is loaded and before any bean, DB connection or the logging system is set up
 * (registered in META-INF/spring.factories), so a refusal stops startup before anything happens.
 *
 * <p>Production (S0, 2026-11-29):
 * <ul>
 *   <li>refuses to start when a secret is blank, equals its application.yml dev default, or is too short —
 *       {@code JWT_SECRET} (≥ 32 chars), {@code SHOPIFY_CLIENT_SECRET} (≥ 32 chars), and the two DB passwords
 *       {@code APP_DB_PASSWORD} / {@code FLYWAY_DB_PASSWORD} (dev default {@code postgres}; a non-default
 *       {@code password=} in the JDBC URL also counts). The message names the variable and the reason, never
 *       the value.</li>
 *   <li>refuses to start without the admin panel's five settings ({@code ADMIN_*}, Super admin A1b —
 *       {@code AdminSettings.problems}).</li>
 *   <li>{@code com.traceability} logs at INFO (application.yml says DEBUG, which stays for local). Added after
 *       the OS environment, so an explicit {@code LOGGING_LEVEL_COM_TRACEABILITY} still wins.</li>
 * </ul>
 * An unknown value (e.g. {@code prod}) refuses too — a typo must never fall back to local.
 * Mail in production is checked where the fallback gateway is created ({@code EmailGatewayConfig}).
 */
public class TracedEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String PROPERTY = "traced.environment";
    public static final String PRODUCTION = "production";
    public static final String LOCAL = "local";

    /** The dev defaults in application.yml — {@code TracedEnvironmentGuardTest.y1} keeps them in sync. */
    static final String JWT_SECRET_DEFAULT = "ZGV2LW9ubHktc2VjcmV0LW5ldmVyLXVzZS1pbi1wcm9kdWN0aW9uLTMyYg==";
    static final String SHOPIFY_CLIENT_SECRET_DEFAULT = "dev-client-secret-development-ok!!";
    static final String DB_PASSWORD_DEFAULT = "postgres";
    static final int MIN_SECRET_CHARS = 32;

    static final String LOG_SOURCE = "tracedEnvironmentLogging";

    private static final Pattern URL_PASSWORD = Pattern.compile("[?&]password=([^&]*)");

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;   // after ConfigDataEnvironmentPostProcessor (application.yml)
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        if (!isProduction(env)) return;
        List<String> problems = productionProblems(env);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("TRACED_ENVIRONMENT=production — refusing to start: "
                    + String.join("; ", problems));
        }
        MutablePropertySources sources = env.getPropertySources();
        MapPropertySource logging = new MapPropertySource(LOG_SOURCE,
                Map.of("logging.level.com.traceability", "INFO"));
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, logging);
        } else {
            sources.addFirst(logging);
        }
    }

    /** True for production, false for local / unset; any other value refuses to start. */
    public static boolean isProduction(org.springframework.core.env.Environment env) {
        String raw = env.getProperty(PROPERTY, LOCAL);
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || v.equals(LOCAL)) return false;
        if (v.equals(PRODUCTION)) return true;
        throw new IllegalStateException(
                "TRACED_ENVIRONMENT must be 'production' or 'local' (unset = local) — refusing to start");
    }

    static List<String> productionProblems(ConfigurableEnvironment env) {
        List<String> problems = new ArrayList<>();
        secret(problems, "JWT_SECRET", env.getProperty("app.jwt.secret"), JWT_SECRET_DEFAULT, MIN_SECRET_CHARS);
        secret(problems, "SHOPIFY_CLIENT_SECRET", env.getProperty("shopify.client-secret"),
                SHOPIFY_CLIENT_SECRET_DEFAULT, MIN_SECRET_CHARS);
        dbPassword(problems, "APP_DB_PASSWORD",
                env.getProperty("spring.datasource.password"), env.getProperty("spring.datasource.url"));
        dbPassword(problems, "FLYWAY_DB_PASSWORD",
                env.getProperty("spring.flyway.password"), env.getProperty("spring.flyway.url"));
        // Super admin A1b: ADMIN_DB_PASSWORD, ADMIN_SESSION_PEPPER, ADMIN_WEBAUTHN_RP_ID, ADMIN_WEBAUTHN_ORIGIN and
        // ADMIN_HOST have no default and are required in production (locally, unset = the admin panel is off).
        problems.addAll(com.traceability.admin.AdminSettings.from(env).problems());
        return problems;
    }

    private static void secret(List<String> problems, String name, String value, String devDefault, int min) {
        if (value == null || value.isBlank()) problems.add(name + " is not set");
        else if (value.equals(devDefault)) problems.add(name + " is the application.yml dev default");
        else if (value.length() < min) problems.add(name + " is shorter than " + min + " characters");
    }

    /** The pool sends the property; a {@code password=} in the JDBC URL overrides it at the driver. */
    private static void dbPassword(List<String> problems, String name, String value, String url) {
        if (usable(value)) return;
        if (url != null) {
            Matcher m = URL_PASSWORD.matcher(url);
            if (m.find() && usable(m.group(1))) return;
        }
        problems.add(name + (value == null || value.isBlank()
                ? " is not set" : " is the application.yml dev default")
                + " (and the JDBC URL carries no other password)");
    }

    private static boolean usable(String v) {
        return v != null && !v.isBlank() && !v.equals(DB_PASSWORD_DEFAULT);
    }
}
