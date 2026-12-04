package com.traceability.admin;

import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Super admin A1b — the admin panel's configuration. Read from the environment; none of the five required values has a
 * default ({@code ADMIN_DB_PASSWORD}, {@code ADMIN_SESSION_PEPPER}, {@code ADMIN_WEBAUTHN_RP_ID},
 * {@code ADMIN_WEBAUTHN_ORIGIN}, {@code ADMIN_HOST}). With any of them unset the admin panel is OFF: every
 * {@code /admin-api/**}, {@code /admin-assets/**} and {@code /admin.html} request answers 404. Production refuses to
 * start without all five ({@code TracedEnvironmentPostProcessor.productionProblems}, through {@link #problems}).
 *
 * <p>{@code ADMIN_DB_USER} (default {@code traced_admin}; on the Supabase session pooler {@code traced_admin.<ref>})
 * and {@code ADMIN_DB_URL} (default: the app's {@code DATABASE_URL}) are not secrets.
 */
public record AdminSettings(String host, String origin, String rpId, String pepper,
                            String dbUrl, String dbUser, String dbPassword) {

    public static final String HOST = "traced.admin.host";
    public static final String ORIGIN = "traced.admin.webauthn.origin";
    public static final String RP_ID = "traced.admin.webauthn.rp-id";
    public static final String PEPPER = "traced.admin.session-pepper";
    public static final String DB_URL = "traced.admin.db.url";
    public static final String DB_USER = "traced.admin.db.username";
    public static final String DB_PASSWORD = "traced.admin.db.password";

    static final int MIN_PEPPER_CHARS = 32;
    static final int MIN_DB_PASSWORD_CHARS = 20;

    public static AdminSettings from(Environment env) {
        String url = env.getProperty(DB_URL, "");
        if (url.isBlank()) url = env.getProperty("spring.datasource.url", "");
        return new AdminSettings(
                trim(env.getProperty(HOST)), trim(env.getProperty(ORIGIN)), trim(env.getProperty(RP_ID)),
                env.getProperty(PEPPER, ""), url, trim(env.getProperty(DB_USER, "traced_admin")),
                env.getProperty(DB_PASSWORD, ""));
    }

    /** True only when every required value is set — otherwise the panel is off (404). */
    public boolean enabled() {
        return !host.isBlank() && !origin.isBlank() && !rpId.isBlank() && !pepper.isBlank() && !dbPassword.isBlank();
    }

    /**
     * Production checks (names only, never values). Local runs don't call this: there, a missing value only turns the
     * panel off.
     */
    public List<String> problems() {
        List<String> p = new ArrayList<>();
        if (host.isBlank()) p.add("ADMIN_HOST is not set");
        else if (!host.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+"))
            p.add("ADMIN_HOST must be a lowercase host name without scheme, port or path");
        if (pepper.isBlank()) p.add("ADMIN_SESSION_PEPPER is not set");
        else if (pepper.length() < MIN_PEPPER_CHARS)
            p.add("ADMIN_SESSION_PEPPER is shorter than " + MIN_PEPPER_CHARS + " characters");
        if (dbPassword.isBlank()) p.add("ADMIN_DB_PASSWORD is not set");
        else if (dbPassword.length() < MIN_DB_PASSWORD_CHARS || dbPassword.equals("postgres"))
            p.add("ADMIN_DB_PASSWORD is shorter than " + MIN_DB_PASSWORD_CHARS + " characters");
        if (origin.isBlank()) p.add("ADMIN_WEBAUTHN_ORIGIN is not set");
        else if (!host.isBlank() && !origin.equals("https://" + host))
            p.add("ADMIN_WEBAUTHN_ORIGIN must be https://<ADMIN_HOST>");
        if (rpId.isBlank()) p.add("ADMIN_WEBAUTHN_RP_ID is not set");
        else if (!host.isBlank() && !(host.equals(rpId) || host.endsWith("." + rpId)))
            p.add("ADMIN_WEBAUTHN_RP_ID must be ADMIN_HOST or a parent domain of it");
        return p;
    }

    /** The Host header (port stripped, lowercase) is exactly ADMIN_HOST. */
    public boolean isAdminHost(String hostHeader) {
        if (hostHeader == null || host.isBlank()) return false;
        String h = hostHeader.trim().toLowerCase(Locale.ROOT);
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(']') < colon) h = h.substring(0, colon);
        return h.equals(host);
    }

    private static String trim(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {   // never the pepper or the password
        return "AdminSettings[host=" + host + ", origin=" + origin + ", rpId=" + rpId + ", dbUser=" + dbUser
                + ", enabled=" + enabled() + "]";
    }
}
