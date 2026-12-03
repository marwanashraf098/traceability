package com.traceability.admin;

import java.util.List;

/**
 * Which admin endpoints need which session stage — the ONE list the admin chain is built from
 * ({@link AdminSecurityConfig}) and {@code AdminEndpointCoverageTest} checks every {@code /admin-api} mapping against.
 * Anything not listed needs a signed-in ({@code full}) session.
 */
public final class AdminEndpoints {

    private AdminEndpoints() {}

    public static final String BASE = "/admin-api";

    public static boolean isApi(String uri) {
        return uri.equals(BASE) || uri.startsWith(BASE + "/");
    }

    /** No session needed (the two entry points). */
    public static final List<String> PUBLIC = List.of(
            BASE + "/auth/login/password",
            BASE + "/auth/enroll/start");

    /** Any live session, whatever its stage. */
    public static final List<String> ANY_SESSION = List.of(
            BASE + "/auth/session",
            BASE + "/auth/logout");

    /** Password checked, passkey owed. */
    public static final List<String> PASSWORD_STAGE = List.of(
            BASE + "/auth/login/passkey/options",
            BASE + "/auth/login/passkey/finish");

    /** Enrollment link opened. */
    public static final List<String> ENROLLING_STAGE = List.of(
            BASE + "/auth/enroll/password");

    /** Registering a passkey: enrollment, the forced second passkey, or signed in (+ step-up, checked in the service). */
    public static final List<String> REGISTER = List.of(
            BASE + "/passkeys/register/options",
            BASE + "/passkeys/register/finish");
}
