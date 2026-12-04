package com.traceability.admin.search;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Super admin A2a — at most {@code traced.admin.search.per-minute} (60) searches per admin in any 60 seconds, in
 * memory (one app instance; nginx also limits the admin API per IP). A refused search is not run and not logged as a
 * search.
 */
@Component
public class AdminSearchRateLimiter {

    static final Duration WINDOW = Duration.ofMinutes(1);

    private final int perMinute;
    private final Clock clock;
    private final Map<UUID, Deque<Instant>> hits = new ConcurrentHashMap<>();

    @Autowired
    public AdminSearchRateLimiter(@Value("${traced.admin.search.per-minute:60}") int perMinute) {
        this(perMinute, Clock.systemUTC());
    }

    AdminSearchRateLimiter(int perMinute, Clock clock) {
        this.perMinute = perMinute;
        this.clock = clock;
    }

    public int perMinute() {
        return perMinute;
    }

    /** True (and counted) when the admin may search now. */
    public boolean tryAcquire(UUID adminUserId) {
        Instant now = clock.instant();
        Deque<Instant> q = hits.computeIfAbsent(adminUserId, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && !q.peekFirst().isAfter(now.minus(WINDOW))) q.pollFirst();
            if (q.size() >= perMinute) return false;
            q.addLast(now);
            return true;
        }
    }
}
