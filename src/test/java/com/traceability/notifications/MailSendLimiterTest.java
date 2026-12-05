package com.traceability.notifications;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shared billing mail limiter spaces sends: N sends at R per second take at least (N − 1) / R seconds, also when
 * they come from several threads at once. Run at 20/s (the production default is 2/s) so the test waits ~0.2 s.
 *
 * Revert check: make acquire() return at once → l1 red.
 */
class MailSendLimiterTest {

    @Test
    void l1_spacesSendsAcrossThreads() throws Exception {
        MailSendLimiter limiter = new MailSendLimiter(20);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        long start = System.nanoTime();
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < 5; i++) fs.add(pool.submit(limiter::acquire));
        for (Future<?> f : fs) f.get();
        long ms = (System.nanoTime() - start) / 1_000_000;
        pool.shutdown();
        assertThat(ms).isGreaterThanOrEqualTo(190);   // 4 gaps × 50 ms
    }

    @Test
    void l2_zeroMeansNoLimit() {
        MailSendLimiter limiter = new MailSendLimiter(0);
        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) limiter.acquire();
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(100);
    }
}
