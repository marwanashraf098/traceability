package com.traceability.admin.snapshot;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Super admin A3p — the background snapshot every 5 minutes (UTC, per RecurringJobZonesTest), plus one run enqueued at
 * startup (fills {@link TenantDirectory}, which lives in memory) and the list pages' "Refresh now" (a forced run). No
 * retries (the next run is five minutes away); never throws. Runs never overlap ({@link TenantSnapshots#run}). Off while
 * the admin panel is off.
 */
@Component
public class AdminSnapshotJob {

    private static final Logger log = LoggerFactory.getLogger(AdminSnapshotJob.class);

    private final TenantSnapshots snapshots;
    private final JobScheduler jobScheduler;

    public AdminSnapshotJob(TenantSnapshots snapshots, JobScheduler jobScheduler) {
        this.snapshots = snapshots;
        this.jobScheduler = jobScheduler;
    }

    @Recurring(id = "admin-tenant-snapshot", cron = "*/5 * * * *", zoneId = "UTC")
    @Job(name = "Admin tenant snapshot", retries = 0)
    public void run() {
        runSafely(false);
    }

    @Job(name = "Admin tenant snapshot (refresh now)", retries = 0)
    public void runFull() {
        runSafely(true);
    }

    private void runSafely(boolean force) {
        try {
            snapshots.run(force);
        } catch (RuntimeException e) {
            log.warn("admin snapshot run failed ({})", e.getClass().getSimpleName());
        }
    }

    /** Queues a forced run now (the list pages' "Refresh now"). */
    public void enqueueFull() {
        jobScheduler.<AdminSnapshotJob>enqueue(job -> job.runFull());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        try {
            if (snapshots.enabled()) jobScheduler.<AdminSnapshotJob>enqueue(job -> job.run());
        } catch (Exception e) {
            log.warn("admin snapshot startup run not enqueued ({}) — the 5-minute schedule still runs",
                    e.getClass().getSimpleName());
        }
    }
}
