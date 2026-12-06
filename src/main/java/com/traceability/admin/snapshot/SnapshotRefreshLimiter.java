package com.traceability.admin.snapshot;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Super admin A3p — at most one forced full snapshot run per {@link #EVERY} across all founders (in memory: the app runs
 * as one instance). {@link #tryAcquire} returns 0 when granted, else the seconds to wait.
 */
public final class SnapshotRefreshLimiter {

    public static final Duration EVERY = Duration.ofMinutes(2);

    private final Clock clock;
    private Instant last;

    public SnapshotRefreshLimiter(Clock clock) {
        this.clock = clock;
    }

    public synchronized long tryAcquire() {
        Instant now = clock.instant();
        if (last != null && now.isBefore(last.plus(EVERY))) {
            return Math.max(1, Duration.between(now, last.plus(EVERY)).toSeconds());
        }
        last = now;
        return 0;
    }
}
