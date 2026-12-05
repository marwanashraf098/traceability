package com.traceability.admin.platform;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Super admin A3 — one cached value (the cross-tenant list views are cached {@link #DEFAULT_TTL} so a page reload never
 * re-reads every tenant). Single-flight: concurrent loads wait for the one running. {@link #invalidate()} after a
 * founder edit (flags) so the next load shows it.
 */
public final class TtlCache<T> {

    public static final Duration DEFAULT_TTL = Duration.ofSeconds(60);

    private final Duration ttl;
    private final Clock clock;
    private T value;
    private Instant loadedAt;

    public TtlCache(Duration ttl, Clock clock) {
        this.ttl = ttl;
        this.clock = clock;
    }

    public TtlCache() {
        this(DEFAULT_TTL, Clock.systemUTC());
    }

    public synchronized T get(Supplier<T> load) {
        Instant now = clock.instant();
        if (value == null || loadedAt == null || !now.isBefore(loadedAt.plus(ttl))) {
            value = load.get();
            loadedAt = now;
        }
        return value;
    }

    public synchronized Instant loadedAt() {
        return loadedAt;
    }

    public synchronized void invalidate() {
        value = null;
        loadedAt = null;
    }
}
