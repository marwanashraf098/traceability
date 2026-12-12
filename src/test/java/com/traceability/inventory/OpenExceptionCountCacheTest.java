package com.traceability.inventory;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ClickUp 123ru7v4m8u — the Needs-attention count runs once at a time per tenant and is kept briefly. */
class OpenExceptionCountCacheTest {

    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();
    private final AtomicLong now = new AtomicLong(0);
    private static final long SECOND = 1_000_000_000L;

    private static ExceptionService.OpenExceptionCounts counts(int total) {
        return new ExceptionService.OpenExceptionCounts(total, 0, total);
    }

    @Test
    void c1_manyRequestsAtOnce_runTheChecksOnce() throws Exception {
        var cache = new OpenExceptionCountCache(60, now::get);
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Future<ExceptionService.OpenExceptionCounts>> answers = new ArrayList<>();
            answers.add(pool.submit(() -> cache.get(A, () -> {
                runs.incrementAndGet();
                started.countDown();
                await(release);
                return counts(7);
            })));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 19; i++) {
                answers.add(pool.submit(() -> cache.get(A, () -> { runs.incrementAndGet(); return counts(99); })));
            }
            Thread.sleep(100);   // let the 19 reach the wait
            release.countDown();
            for (var f : answers) assertThat(f.get(5, TimeUnit.SECONDS).total()).isEqualTo(7);
            assertThat(runs.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void c2_keptForTheTtl_thenRunAgain() {
        var cache = new OpenExceptionCountCache(60, now::get);
        AtomicInteger runs = new AtomicInteger();
        assertThat(cache.get(A, () -> counts(runs.incrementAndGet())).total()).isEqualTo(1);
        now.addAndGet(59 * SECOND);
        assertThat(cache.get(A, () -> counts(runs.incrementAndGet())).total()).isEqualTo(1);
        now.addAndGet(2 * SECOND);
        assertThat(cache.get(A, () -> counts(runs.incrementAndGet())).total()).isEqualTo(2);
        assertThat(runs.get()).isEqualTo(2);
    }

    @Test
    void c3_tenantsAreKeptApart() {
        var cache = new OpenExceptionCountCache(60, now::get);
        assertThat(cache.get(A, () -> counts(3)).total()).isEqualTo(3);
        assertThat(cache.get(B, () -> counts(5)).total()).isEqualTo(5);
        assertThat(cache.get(A, () -> counts(9)).total()).isEqualTo(3);
    }

    @Test
    void c4_invalidate_nextRequestRunsAgain() {
        var cache = new OpenExceptionCountCache(60, now::get);
        cache.get(A, () -> counts(3));
        cache.get(B, () -> counts(5));
        cache.invalidate(A);
        assertThat(cache.get(A, () -> counts(4)).total()).isEqualTo(4);
        assertThat(cache.get(B, () -> counts(6)).total()).isEqualTo(5);
    }

    @Test
    void c5_aFailureIsNeverKept() {
        var cache = new OpenExceptionCountCache(60, now::get);
        assertThatThrownBy(() -> cache.get(A, () -> { throw new IllegalStateException("db down"); }))
            .isInstanceOf(IllegalStateException.class);
        assertThat(cache.get(A, () -> counts(2)).total()).isEqualTo(2);
    }

    @Test
    void c6_zeroSeconds_neverKept() {
        var cache = new OpenExceptionCountCache(0, now::get);
        assertThat(cache.get(A, () -> counts(1)).total()).isEqualTo(1);
        assertThat(cache.get(A, () -> counts(2)).total()).isEqualTo(2);
    }

    @Test
    void c7_waitersShareTheLeadersFailure_andTheNextRequestRunsAgain() throws Exception {
        var cache = new OpenExceptionCountCache(60, now::get);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> leader = pool.submit(() -> cache.get(A, () -> {
                started.countDown();
                await(release);
                throw new IllegalStateException("timeout");
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> waiter = pool.submit(() -> cache.get(A, () -> counts(42)));
            Thread.sleep(100);
            release.countDown();
            assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            // The waiter either shared the failure or (if it arrived after it) ran its own checks.
            try {
                assertThat(((ExceptionService.OpenExceptionCounts) waiter.get(5, TimeUnit.SECONDS)).total()).isEqualTo(42);
            } catch (java.util.concurrent.ExecutionException e) {
                assertThat(e.getCause()).isInstanceOf(IllegalStateException.class);
            }
            assertThat(cache.get(A, () -> counts(8)).total()).isIn(8, 42);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void c8_invalidateWhileARunIsInFlight_itsAnswerIsNotKept() throws Exception {
        var cache = new OpenExceptionCountCache(60, now::get);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ExceptionService.OpenExceptionCounts> run = pool.submit(() -> cache.get(A, () -> {
                started.countDown();
                await(release);
                return counts(1);
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            cache.invalidate(A);
            release.countDown();
            assertThat(run.get(5, TimeUnit.SECONDS).total()).isEqualTo(1);
            assertThat(cache.get(A, () -> counts(2)).total()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("latch timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
