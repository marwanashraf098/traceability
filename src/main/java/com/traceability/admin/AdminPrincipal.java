package com.traceability.admin;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** The admin behind a request (set by {@link AdminSessionFilter}). */
public record AdminPrincipal(UUID sessionId, UUID adminUserId, String email, Stage stage, Instant stepUpAt) {

    /** Step-up = a fresh passkey assertion within this window (used by passkey changes now, approvals later). */
    public static final Duration STEP_UP_WINDOW = Duration.ofMinutes(5);

    public enum Stage {
        /** Password checked; the passkey is still owed. */
        PASSWORD,
        /** An enrollment link was opened: set the password, register passkeys. */
        ENROLLING,
        /** Signed in with the only passkey — must register a second before anything else. */
        SECOND_PASSKEY,
        /** Signed in. */
        FULL;

        public String db() { return name().toLowerCase(); }

        public String authority() { return "ADMIN_STAGE_" + name(); }

        public static Stage fromDb(String v) { return Stage.valueOf(v.toUpperCase()); }
    }

    public boolean steppedUp(Instant now) {
        return stepUpAt != null && !stepUpAt.isBefore(now.minus(STEP_UP_WINDOW));
    }
}
