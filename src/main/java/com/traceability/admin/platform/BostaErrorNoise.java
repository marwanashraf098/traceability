package com.traceability.admin.platform;

import java.util.List;

/**
 * Super admin A3b — Bosta errors the Health page does NOT count (A3 spec: "Bosta API errors last 1h minus the known-noise
 * list"). No such list existed in code before A3, so it lives here, in one constants class. Each entry is a
 * case-insensitive substring of {@code webhook_events.error} / {@code bosta_discovery_failures.last_error}:
 * <ul>
 *   <li>rate limiting — Bosta's 429; the shared limiter / {@code rate_limit_retries} already retries it;</li>
 *   <li>a delivery Bosta no longer returns (deleted / not found) — the poll moves on, nothing for anyone to do;</li>
 *   <li>a duplicate webhook — the idempotency key already handled it.</li>
 * </ul>
 * A known-bad API key is not an error here at all: those webhooks are stored 'skipped' (V229) and the tenant shows
 * "Bosta key rejected" instead.
 */
public final class BostaErrorNoise {

    private BostaErrorNoise() {}

    public static final List<String> PATTERNS = List.of("rate limit", "429", "too many requests", "not found", "404",
            "duplicate");

    /** SQL: {@code <column>} is not noise. Patterns are constants (no input), so they are inlined safely. */
    public static String notNoiseSql(String column) {
        StringBuilder b = new StringBuilder("(").append(column).append(" IS NULL OR NOT (");
        for (int i = 0; i < PATTERNS.size(); i++) {
            if (i > 0) b.append(" OR ");
            b.append(column).append(" ILIKE '%").append(PATTERNS.get(i).replace("'", "''")).append("%'");
        }
        return b.append("))").toString();
    }
}
