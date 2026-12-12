package com.traceability.inventory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The Needs-attention count ({@code GET /exceptions/count}) runs every alert check for the tenant. It is asked on
 * every page load (the shell's bell, the Overview), so a slow check used to stack up one copy per request —
 * 2026-12-09 Dolt.eg: 45 copies of guided_unpack, 84 s each (ClickUp 123ru7v4m8u).
 *
 * Per tenant: ONE run at a time (every request that arrives while it runs waits for that run's answer, holding no
 * DB connection — the wait is outside any transaction), and its answer is kept for {@code exceptions.count-cache-seconds}
 * (60). A failed run is never kept. {@link #invalidate} drops a tenant's answer (resolve / re-push), so the next
 * request runs the checks again; a run already in flight still answers the requests waiting on it.
 *
 * Only the count is kept here. The list, the digest and the immediate-alert jobs call
 * {@link ExceptionService#detectAllOpen()} directly, as before.
 */
@Component
public class OpenExceptionCountCache {

    private final long ttlNanos;
    private final LongSupplier nanoTime;
    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();

    @Autowired
    public OpenExceptionCountCache(@Value("${exceptions.count-cache-seconds:60}") long ttlSeconds) {
        this(ttlSeconds, System::nanoTime);
    }

    OpenExceptionCountCache(long ttlSeconds, LongSupplier nanoTime) {
        if (ttlSeconds < 0) throw new IllegalArgumentException("exceptions.count-cache-seconds must be >= 0");
        this.ttlNanos = ttlSeconds * 1_000_000_000L;
        this.nanoTime = nanoTime;
    }

    private static final class Entry {
        final CompletableFuture<ExceptionService.OpenExceptionCounts> future = new CompletableFuture<>();
        volatile long doneAt;
    }

    /** The tenant's count: a fresh kept answer, the answer of the run in flight, or a new run by this caller. */
    public ExceptionService.OpenExceptionCounts get(UUID tenantId, Supplier<ExceptionService.OpenExceptionCounts> compute) {
        while (true) {
            Entry current = entries.get(tenantId);
            if (current != null) {
                if (!current.future.isDone()) return await(current);
                if (!current.future.isCompletedExceptionally() && nanoTime.getAsLong() - current.doneAt < ttlNanos) {
                    return current.future.join();
                }
            }
            Entry mine = new Entry();
            boolean leader = current == null
                ? entries.putIfAbsent(tenantId, mine) == null
                : entries.replace(tenantId, current, mine);
            if (!leader) continue;   // another request started a run first — wait for that one
            try {
                ExceptionService.OpenExceptionCounts counts = compute.get();
                mine.doneAt = nanoTime.getAsLong();
                mine.future.complete(counts);
                return counts;
            } catch (RuntimeException | Error e) {
                entries.remove(tenantId, mine);   // never keep a failure
                mine.future.completeExceptionally(e);
                throw e;
            }
        }
    }

    /** Drop the tenant's kept answer so the next request runs the checks again. */
    public void invalidate(UUID tenantId) {
        Entry current = entries.get(tenantId);
        if (current != null && current.future.isDone()) entries.remove(tenantId, current);
        else if (current != null) {
            // A run is in flight: let its waiters have its answer, but don't keep it afterwards.
            current.future.whenComplete((v, e) -> entries.remove(tenantId, current));
        }
    }

    private static ExceptionService.OpenExceptionCounts await(Entry entry) {
        try {
            return entry.future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw e;
        }
    }
}
