package com.traceability.integrations.bosta;

/**
 * Our own limiter had no token within the caller's wait (2026-11-28): no request was sent and Bosta
 * didn't refuse anything. A subclass of {@link BostaRateLimitException}, so every caller that reschedules
 * on a rate limit keeps doing exactly that; a caller that wants to tell the two apart (the settlement
 * refresh: retry, then stop the tenant's run WITHOUT a backoff) catches this one first. A key blocked by
 * a real Bosta 429 still throws the plain {@link BostaRateLimitException}.
 */
public class BostaLimiterWaitException extends BostaRateLimitException {

    public BostaLimiterWaitException(long retryAfterSeconds) {
        super(retryAfterSeconds);
    }
}
